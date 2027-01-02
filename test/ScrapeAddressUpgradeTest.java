import models.Agent;
import models.ScrapeJob;
import models.ScrapeJobPage;
import models.ScrapeJobVersion;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.EventLogger;
import services.Tx;
import services.scrape.ScrapeAddress;
import services.scrape.ScrapeAddressUpgrade;
import services.scrape.ScrapeAddressUpgrade.Result;
import services.scrape.ScrapeIndex;
import services.scrape.ScrapeJobFiles;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeJobService.AgainResult;
import services.scrape.ScrapeRung;
import services.scrape.ScrapeVersions;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.MessageSearchTestHooks;
import utils.AppClock;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/** What a start makes of the scrapes an earlier JClaw left (JF-1829), on rows as that one wrote them. */
class ScrapeAddressUpgradeTest extends ScrapeJobUnitTest {

    private static final String SITE = "https://old.test/docs";
    // The database keeps microseconds, and Linux's clock gives nanoseconds.
    private static final Instant ASKED = AppClock.now().minus(Duration.ofDays(30)).truncatedTo(ChronoUnit.MICROS);

    @Test
    void aScrapeGetsItsAddressAndItsRunBecomesItsFirstVersion() {
        var agent = agent("su-one");
        var id = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 2);

        assertEquals(List.of("Scrape job %d: version 1 is the latest".formatted(id)),
                upgradeSays(new Result(1, 0), id));

        ScrapeJob job = Tx.run(() -> ScrapeJob.findById(id));
        assertEquals(ScrapeAddress.hash(SITE), job.addressHash);
        assertEquals(ASKED, job.askedAt);
        assertEquals(1, job.runNumber);
        assertEquals(List.of("1 SUCCEEDED 2 scrapes/%d null".formatted(id)), versions(id));
        assertEquals(List.of("1 scrapes/%d/0001.md".formatted(id), "1 scrapes/%d/0002.md".formatted(id)), pagesIn(id));
    }

    @Test
    void aStartWithNothingToDoChangesNothing() {
        var agent = agent("su-twice");
        var id = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);
        ScrapeAddressUpgrade.run();
        var before = versions(id);

        assertEquals(new Result(0, 0), ScrapeAddressUpgrade.run());

        assertEquals(before, versions(id));
    }

    @Test
    void severalScrapesOfOneAddressBecomeVersionsOfTheNewestInTheOrderRunsWouldHaveLeft() {
        var agent = agent("su-several");
        var first = old(agent, "http://www.OLD.test/docs", ScrapeJob.State.SUCCEEDED, 2);
        var second = old(agent, "https://old.test/docs/", ScrapeJob.State.FAILED, 1);
        var third = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 3);
        var fourth = old(agent, SITE, ScrapeJob.State.CANCELLED, 1);
        var elsewhere = old(agent, SITE + "?q=1", ScrapeJob.State.SUCCEEDED, 1);
        var another = agent("su-several-other");
        var theirs = old(another, SITE, ScrapeJob.State.SUCCEEDED, 1);

        assertEquals(new Result(3, 3), ScrapeAddressUpgrade.run());

        assertEquals(List.of("3 SUCCEEDED 3 scrapes/%d %d".formatted(third, third),
                "4 CANCELLED 1 scrapes/%d null".formatted(fourth),
                "1 SUCCEEDED 2 scrapes/%d %d".formatted(first, first),
                "2 FAILED 1 scrapes/%d %d".formatted(second, second)), versions(fourth));
        assertEquals(List.of("1 scrapes/%d/0001.md".formatted(first), "1 scrapes/%d/0002.md".formatted(first),
                "2 scrapes/%d/0001.md".formatted(second), "3 scrapes/%d/0001.md".formatted(third),
                "3 scrapes/%d/0002.md".formatted(third), "3 scrapes/%d/0003.md".formatted(third),
                "4 scrapes/%d/0001.md".formatted(fourth)), pagesIn(fourth), "every page is there");
        assertEquals(List.of(fourth, elsewhere), scrapesOf(agent));
        assertEquals(List.of(theirs), scrapesOf(another));
        assertEquals(List.of(fourth, fourth, fourth), Tx.run(() ->
                List.of(first, second, third).stream().map(id -> ScrapeVersions.holding(id).id).toList()));
        assertNull(Tx.run(() -> ScrapeVersions.holding(fourth)));
    }

    @Test
    void theNewestScrapeThatHasNotEndedIsTheOneThatGoesOn() {
        var agent = agent("su-unfinished");
        var finished = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);
        var running = old(agent, SITE, ScrapeJob.State.RUNNING, 2);
        var paused = old(agent, SITE, ScrapeJob.State.PAUSED, 2);
        var newest = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);

        assertEquals(new Result(1, 3), ScrapeAddressUpgrade.run());

        assertEquals(List.of(paused), scrapesOf(agent));
        ScrapeJob job = Tx.run(() -> ScrapeJob.findById(paused));
        assertEquals(ScrapeJob.State.PAUSED, job.state);
        assertEquals(4, job.runNumber);
        assertEquals("scrapes/" + paused, job.runFolder());
        assertEquals(List.of("3 SUCCEEDED 1 scrapes/%d %d".formatted(newest, newest),
                "1 SUCCEEDED 1 scrapes/%d %d".formatted(finished, finished),
                "2 CANCELLED 2 scrapes/%d %d".formatted(running, running)), versions(paused));
        assertEquals("ended by an upgrade: another scrape of this address goes on",
                Tx.run(() -> ScrapeVersions.numbered(paused, 2).stopReason));
        assertEquals(List.of(4, 4), Tx.run(() -> {
            List<ScrapeJobPage> resumable = ScrapeJobPage.find("job.id = ?1 AND harvest IS NOT NULL", paused).fetch();
            return resumable.stream().map(page -> page.runNumber).toList();
        }), "only the run that can resume keeps what a resume replays");
    }

    @Test
    void aScrapeThatReadNothingLeavesNoVersion() {
        var agent = agent("su-nothing");
        old(agent, SITE, ScrapeJob.State.FAILED, 0);
        var read = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);
        var readElsewhere = old(agent, SITE + "/b", ScrapeJob.State.SUCCEEDED, 1);
        var failedElsewhere = old(agent, SITE + "/b", ScrapeJob.State.FAILED, 0);

        assertEquals(new Result(2, 2), ScrapeAddressUpgrade.run());

        assertEquals(List.of(read, failedElsewhere), scrapesOf(agent));
        assertEquals(List.of("2 SUCCEEDED 1 scrapes/%d null".formatted(read)), versions(read));
        assertEquals(List.of("1 SUCCEEDED 1 scrapes/%d %d".formatted(readElsewhere, readElsewhere)),
                versions(failedElsewhere));
        assertEquals(ScrapeJob.State.FAILED, state(failedElsewhere).state(), "its page still says why it failed");
    }

    @Test
    void aScrapeWhoseFilesAreGoneUpgradesAndSaysSo() throws Exception {
        var agent = agent("su-gone");
        var gone = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 2);
        deleteTree(AgentService.workspacePath(agent.name).resolve("scrapes/" + gone));
        var there = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);

        assertEquals(new Result(1, 1), ScrapeAddressUpgrade.run());

        assertEquals(List.of("2 SUCCEEDED 1 scrapes/%d null".formatted(there),
                "1 SUCCEEDED 2 scrapes/%d %d".formatted(gone, gone)), versions(there));
        assertEquals(3, pagesIn(there).size());
        assertTrue(ScrapeJobFiles.missing(agent.name, "scrapes/" + gone));
        assertFalse(ScrapeJobFiles.missing(agent.name, "scrapes/" + there));
    }

    @Test
    void scrapesAnEarlierReleaseAddedBesideOneWithVersionsJoinThem() {
        var agent = agent("su-back");
        var keyed = submit(agent, null, SITE, crawler(null, fetched(SITE, "# First")), NO_TURN);
        awaitEnd(keyed);
        Tx.run(() -> ScrapeJobService.runAgainForTest(keyed, null, request(SITE), false,
                crawler(null, fetched(SITE, "# Second")), NO_TURN));
        awaitEnd(keyed);
        Tx.run(() -> ScrapeVersions.move(keyed, 1, 0, List.of(2L, 1L)));
        var later = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);

        assertEquals(List.of("Scrape job %d: it has no version any more".formatted(keyed),
                "Scrape job %d: version 3 is the latest".formatted(later)), upgradeSays(new Result(1, 1), keyed, later));

        assertEquals(List.of(later), scrapesOf(agent));
        assertEquals(List.of("3 SUCCEEDED 1 scrapes/%d null".formatted(later),
                "1 SUCCEEDED 1 scrapes/%d/v1 %d".formatted(keyed, keyed),
                "2 SUCCEEDED 1 scrapes/%d/v2 %d".formatted(keyed, keyed)), versions(later), "the operator's order is kept");
        assertEquals(ScrapeAddress.hash(SITE), Tx.run(() -> ScrapeJob.<ScrapeJob>findById(later).addressHash));
    }

    @Test
    void aScrapeThatHasSeveralVersionsAndGoesOnTakesThoseOfOneAnEarlierReleaseAdded() {
        var agent = agent("su-back-paused");
        var keyed = submit(agent, null, SITE, crawler(null, fetched(SITE, "# First")), NO_TURN);
        awaitEnd(keyed);
        for (var heading : List.of("# Second", "# Third")) {
            Tx.run(() -> ScrapeJobService.runAgainForTest(keyed, null, request(SITE), false,
                    crawler(null, fetched(SITE, heading)), NO_TURN));
            awaitEnd(keyed);
        }
        Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(keyed);
            job.runNumber = 4;
            job.folder = "scrapes/%d/v4".formatted(keyed);
            job.state = ScrapeJob.State.PAUSED;
            job.save();
        });
        var later = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);

        assertEquals(new Result(1, 1), ScrapeAddressUpgrade.run());

        assertEquals(List.of(keyed), scrapesOf(agent));
        assertEquals(List.of("1 SUCCEEDED 1 scrapes/%d %d".formatted(later, later),
                "4 SUCCEEDED 1 scrapes/%d/v3 null".formatted(keyed), "3 SUCCEEDED 1 scrapes/%d/v2 null".formatted(keyed),
                "2 SUCCEEDED 1 scrapes/%d/v1 null".formatted(keyed)), versions(keyed));
        assertEquals(List.of("1 scrapes/%d/0001.md".formatted(later), "2 scrapes/%d/v1/0001.md".formatted(keyed),
                "3 scrapes/%d/v2/0001.md".formatted(keyed), "4 scrapes/%d/v3/0001.md".formatted(keyed)), pagesIn(keyed));
        assertEquals(5, (int) Tx.run(() -> ScrapeJob.<ScrapeJob>findById(keyed).runNumber));
    }

    @Test
    void anAddressThatCannotBeUpgradedWaitsForTheNextStartAndHoldsUpNoOther() {
        var agent = agent("su-locked");
        var locked = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);
        var free = old(agent, SITE + "/b", ScrapeJob.State.SUCCEEDED, 1);

        var result = RaceFixture.whileHolding(() -> {
            ScrapeJob held = ScrapeJob.findById(locked);
            held.interruptions = 1;
            held.save();
        }, ScrapeAddressUpgrade::run);

        assertEquals(new Result(1, 0), result);
        assertEquals(1, versions(free).size());
        assertEquals(List.of(), versions(locked));
        assertEquals(new Result(1, 0), ScrapeAddressUpgrade.run());
        assertEquals(1, versions(locked).size());
    }

    @Test
    void anUpgradedScrapeRunsAgainAsItsNextVersionBesideItsOldFiles() throws Exception {
        var agent = agent("su-again");
        old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);
        var id = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 1);
        ScrapeAddressUpgrade.run();

        assertEquals(AgainResult.QUEUED, Tx.run(() -> ScrapeJobService.runAgainForTest(id, null, request(SITE), false,
                crawler(null, fetched(SITE, "# New")), NO_TURN)));
        awaitEnd(id);

        assertEquals("3 SUCCEEDED 1 scrapes/%1$d/v3 null".formatted(id), versions(id).getFirst());
        assertEquals("# New", read(agent, "scrapes/%d/v3/0001.md".formatted(id)));
        assertEquals("# Old 1", read(agent, "scrapes/%d/0001.md".formatted(id)));
    }

    /** Going back to an earlier JClaw for a while adds a scrape without a hash beside an indexed one. */
    @Test
    void theSearchOfAMergedScrapeGoesOnInTheOneItWentInto() throws IOException {
        var agent = agent("su-search");
        MessageSearchTestHooks.setRepository(new DirectLuceneMessageSearchRepository());
        try (var _ = LuceneTestIndex.openLease()) {
            var merged = submit(agent, null, SITE, crawler(null, fetched(SITE, "walrus")), NO_TURN);
            awaitEnd(merged);
            ScrapeIndexUnitTest.searchable(merged);
            var kept = old(agent, SITE, ScrapeJob.State.SUCCEEDED, 2);

            assertEquals(new Result(1, 1), ScrapeAddressUpgrade.run());

            ScrapeIndexUnitTest.awaitStatus("v2, 2 pages, 0 left out", kept);
            assertEquals("off", ScrapeIndexUnitTest.status(merged));
            ScrapeIndexUnitTest.awaitDocuments(2);
            assertEquals(List.of("# Old 1", "# Old 2"), ScrapeIndex.search(List.of(kept), "old", 10).hits().stream()
                    .map(ScrapeIndex.Hit::snippet).sorted().toList());
        } finally {
            MessageSearchTestHooks.setRepository(null);
        }
    }

    /** What the upgrade logs of the latest version of {@code ids}. */
    private static List<String> upgradeSays(Result expected, Long... ids) {
        var of = Arrays.stream(ids).map("Scrape job %d: "::formatted).toList();
        return EventLogger.captureMatchingForTest(e -> of.stream().anyMatch(e.message()::startsWith),
                _ -> assertEquals(expected, ScrapeAddressUpgrade.run()))
                .stream().map(EventLogger.Captured::message).toList();
    }

    /** A scrape as a JClaw from before versions left it: no address hash, no folder, its files in {@code scrapes/ID/}. */
    private static Long old(Agent agent, String url, ScrapeJob.State state, int fetched) {
        return Tx.run(() -> {
            var job = new ScrapeJob();
            job.agent = Agent.findById(agent.id);
            job.url = url;
            job.options = "{\"url\":\"%s\"}".formatted(url);
            job.state = state;
            job.pagesRead = fetched;
            job.pagesFetched = fetched;
            job.createdAt = ASKED;
            insertWithoutAHash(job);
            IntStream.rangeClosed(1, fetched).forEach(i -> {
                var file = "scrapes/%d/%04d.md".formatted(job.id, i);
                AgentService.writeWorkspaceFile(agent.name, file, "# Old " + i);
                var page = new ScrapeJobPage();
                page.job = job;
                page.pageIndex = i;
                page.url = url + "#" + i;
                page.servedBy = ScrapeRung.PLAIN;
                page.outcome = ScrapeJobPage.Outcome.FETCHED;
                page.file = file;
                page.harvest = state.terminal() ? null : "{}";
                page.fetchedAt = ASKED;
                page.save();
            });
            return job.id;
        });
    }

    /** Saving a scrape gives it a hash, which the constraint allows one of: saved under an address of its own first. */
    private static void insertWithoutAHash(ScrapeJob job) {
        var url = job.url;
        job.url = "https://unsaved.test/" + System.nanoTime();
        job.save();
        job.url = url;
        job.addressHash = null;
        job.askedAt = null;
        job.save();
        JPA.em().flush();
    }

    private static List<Long> scrapesOf(Agent agent) {
        return Tx.run(() -> {
            List<ScrapeJob> jobs = ScrapeJob.find("agent.id = ?1 ORDER BY id", agent.id).fetch();
            return jobs.stream().map(job -> job.id).toList();
        });
    }

    /** Each version, the latest first, as "number state pages folder former id". */
    private static List<String> versions(Long id) {
        return Tx.run(() -> ScrapeVersions.inOrder(id).stream().map(ScrapeAddressUpgradeTest::told).toList());
    }

    private static String told(ScrapeJobVersion version) {
        return "%d %s %d %s %s".formatted(version.number, version.state, version.pagesFetched, version.folder,
                version.formerJobId);
    }

    /** Each page as "version number file". */
    private static List<String> pagesIn(Long id) {
        return Tx.run(() -> {
            List<ScrapeJobPage> pages = ScrapeJobPage.find("job.id = ?1 ORDER BY runNumber, pageIndex", id).fetch();
            return pages.stream().map(page -> page.runNumber + " " + page.file).toList();
        });
    }
}
