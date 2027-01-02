import com.google.gson.JsonParser;
import models.Agent;
import models.ScrapeJob;
import models.ScrapeJobPage;
import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.AfterEach;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.Tx;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeReason;
import services.scrape.ScrapeRung;
import tools.WebScrapeTool;
import tools.scrape.CrawlListener;
import tools.scrape.PageHarvest;
import tools.scrape.ScrapeJobRequest;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * What the tests of background scrapes share: crawlers that fetch nothing, agents of their own, and reads that see only
 * what has been committed.
 */
public abstract class ScrapeJobUnitTest extends UnitTest {

    protected static final Duration WAIT = Duration.ofSeconds(20);

    protected static final ScrapeJobService.CompletionTurn NO_TURN = (_, _, _, _) -> {};

    protected final List<Agent> agents = new ArrayList<>();

    protected final List<CountDownLatch> releases = new ArrayList<>();
    private int submitted;

    @AfterEach
    void cleanUp() throws Exception {
        releases.forEach(CountDownLatch::countDown);
        for (var agent : agents) {
            await(() -> Tx.run(() -> ScrapeJob.count("agent.id = ?1 AND state IN (?2, ?3)", agent.id,
                    ScrapeJob.State.PENDING, ScrapeJob.State.RUNNING)) == 0, "the agent's jobs end");
            Tx.run(() -> {
                Agent row = Agent.findById(agent.id);
                if (row != null) AgentService.delete(row);
                return null;
            });
            deleteTree(AgentService.workspacePath(agent.name));
        }
    }

    /** Reads one page, then holds its job RUNNING until the job is stopped or the test releases it. */
    protected final class Blocker implements ScrapeJobService.Crawler {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean stoppedByFlag;
        volatile boolean sawInterrupt;

        Blocker() {
            releases.add(release);
        }

        @Override
        public WebScrapeTool.JobCrawl crawl(ScrapeJobRequest request, CrawlListener listener,
                                            CrawlListener.Resume resume) {
            listener.discovered(2);
            if (!resume.recorded().containsKey(request.url() + "one")) {
                listener.page(fetched(request.url() + "one", "# One"));
            }
            started.countDown();
            try {
                while (!listener.stopRequested() && !release.await(20, TimeUnit.MILLISECONDS)) {
                    // held until stopped or released
                }
            } catch (InterruptedException _) {
                sawInterrupt = true;
                Thread.currentThread().interrupt();
            }
            stoppedByFlag = listener.stopRequested();
            if (Thread.currentThread().isInterrupted()) sawInterrupt = true;
            return new WebScrapeTool.JobCrawl("Scraped 1 page\n", null, null);
        }
    }

    /**
     * Reads {@code one}, then holds until it is stopped; handed {@code one} back on a resume, reads
     * {@code two} and finishes. Records what each run was handed.
     */
    protected static ScrapeJobService.Crawler resumable(List<CrawlListener.Resume> runs) {
        return (_, listener, resume) -> {
            runs.add(resume);
            listener.discovered(2);
            if (!resume.recorded().containsKey("https://jobs.test/one")) {
                listener.page(fetched("https://jobs.test/one", "# One"));
                AwaitFixture.await().atMost(WAIT).until(listener::stopRequested);
                return new WebScrapeTool.JobCrawl("Scraped 1 page\n", "stopped on request", null);
            }
            listener.page(fetched("https://jobs.test/two", "# Two"));
            return new WebScrapeTool.JobCrawl("Scraped 2 pages\n", null, null);
        };
    }

    /** Put a job's row back to RUNNING, as a stopped app leaves it, having been left so {@code before} times already. */
    protected static void leftRunning(Long id, int before) {
        Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            job.state = ScrapeJob.State.RUNNING;
            job.interruptions = before;
            job.save();
            return null;
        });
    }

    protected static long pagesOf(Long id) {
        return Tx.run(() -> ScrapeJobPage.count("job.id = ?1", id));
    }

    protected static JobState awaitState(Long id, ScrapeJob.State wanted) {
        var now = new AtomicReference<JobState>();
        await(() -> {
            now.set(state(id));
            return now.get() != null && now.get().state() == wanted;
        }, "job " + id + " is " + wanted);
        return now.get();
    }

    protected static ScrapeJobService.Crawler crawler(String stoppedBecause, CrawlListener.Page... pages) {
        return (request, listener, _) -> {
            listener.discovered(pages.length);
            for (var page : pages) listener.page(page);
            return new WebScrapeTool.JobCrawl("Scraped %d pages from %s\n".formatted(pages.length, request.url()),
                    stoppedBecause, null);
        };
    }

    protected static CrawlListener.Page fetched(String url, String content) {
        return new CrawlListener.Page(url, url, 0, ScrapeRung.PLAIN, ScrapeReason.OK, content,
                new PageHarvest(url, List.of(URI.create(url + "next")), Map.of(), false));
    }

    protected static CrawlListener.Page blocked(String url) {
        return new CrawlListener.Page(url, url, 1, ScrapeRung.PLAIN, ScrapeReason.TURNSTILE, null, null);
    }

    protected static ScrapeJobRequest request(String url) {
        return ScrapeJobRequest.forOperator(JsonParser.parseString(
                "{\"url\":\"%s\",\"maxPages\":10,\"maxDepth\":1}".formatted(url)).getAsJsonObject());
    }

    protected Agent agent(String prefix) {
        return agent(prefix, "openrouter", "gpt-4.1");
    }

    protected Agent agent(String prefix, String provider, String model) {
        var name = prefix + "-" + (System.nanoTime() % 1_000_000_000L);
        var agent = Tx.run(() -> AgentService.create(name, provider, model));
        agents.add(agent);
        return agent;
    }

    protected static Long conversation(Agent agent, String channel, String peer) {
        return Tx.run(() -> ConversationService.create(Agent.findById(agent.id), channel, peer).id);
    }

    /** A job of an address no other in the test has: an agent has one for an address. */
    protected Long submit(Agent agent, Long conversationId, ScrapeJobService.Crawler crawler,
                          ScrapeJobService.CompletionTurn turn) {
        return submit(agent, conversationId, "https://jobs.test/%d/".formatted(++submitted), crawler, turn);
    }

    protected static Long submit(Agent agent, Long conversationId, String url, ScrapeJobService.Crawler crawler,
                                 ScrapeJobService.CompletionTurn turn) {
        return Tx.run(() -> ScrapeJobService.submitForTest(agent, conversationId, request(url), false, crawler, turn).id);
    }

    protected record JobState(ScrapeJob.State state, int pagesRead, int pagesFetched, int pagesDiscovered,
                            String stopReason, String errorMessage, Long conversationId) {}

    protected record PageRow(int index, ScrapeJobPage.Outcome outcome, String reason, String file) {}

    protected static JobState state(Long id) {
        return Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            return job == null ? null : new JobState(job.state, job.pagesRead, job.pagesFetched, job.pagesDiscovered,
                    job.stopReason, job.errorMessage, job.conversation == null ? null : job.conversation.id);
        });
    }

    protected static List<PageRow> pages(Long id) {
        return Tx.run(() -> {
            List<ScrapeJobPage> rows = ScrapeJobPage.find("job.id = ?1 ORDER BY pageIndex", id).fetch();
            return rows.stream().map(p -> new PageRow(p.pageIndex, p.outcome, p.reason, p.file)).toList();
        });
    }

    protected static JobState awaitEnd(Long id) {
        var end = new AtomicReference<JobState>();
        await(() -> {
            var now = state(id);
            end.set(now);
            return now != null && now.state().terminal();
        }, "job " + id + " ends");
        return end.get();
    }

    protected static void await(BooleanSupplier condition, String what) {
        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> assertTrue(condition.getAsBoolean(), what));
    }

    /** Fails as soon as {@code check} does within {@code window}: what must not happen in it never does. */
    protected static void holdsFor(Duration window, ThrowingRunnable check) {
        AwaitFixture.await().during(window).atMost(window.plusSeconds(5))
                .failFast("broken within " + window.toMillis() + " ms", check)
                .untilAsserted(check);
    }

    protected static String read(Agent agent, String path) throws IOException {
        return Files.readString(AgentService.workspacePath(agent.name).resolve(path));
    }

    protected static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
