import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Config;
import models.ScrapeJob;
import models.ScrapeJobPage;
import models.ScrapeJobVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.Tx;
import services.scrape.ScrapeJobFiles;
import services.scrape.ScrapeRung;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;
import services.search.MessageSearchTestHooks;
import tools.scrape.DataImpulsePlans;
import tools.scrape.ScrapeJobRequest;
import tools.scrape.WebScrapeSettings;
import utils.AppClock;
import utils.GsonHolder;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * {@code /api/scrape-jobs} (JCLAW-1272): the operator's form route, and each agent reaching only its
 * own jobs.
 *
 * <p>The jobs the access cases read are seeded already finished, so no scheduler starts them. No
 * {@code Fixtures.deleteDatabase}: every row here belongs to an agent this class names.
 */
class ApiScrapeJobsControllerTest extends FunctionalTest {

    private static final String AGENT_SCOPE = "agent_scope";

    private final List<String> agentNames = new ArrayList<>();
    private Long callerId;
    private Long alienId;
    private Long ownJobId;
    private Long alienJobId;

    @BeforeEach
    void seed() {
        AuthFixture.seedAdminPassword("changeme");
        var suffix = String.valueOf(System.nanoTime() % 1_000_000_000L);
        var callerName = "sjapi-caller-" + suffix;
        var alienName = "sjapi-alien-" + suffix;
        agentNames.add(callerName);
        agentNames.add(alienName);
        var ids = Tx.run(() -> {
            var caller = agentNamed(callerName);
            var alien = agentNamed(alienName);
            return new Long[]{caller.id, alien.id, finishedJob(caller, 3).id, finishedJob(alien, 1).id};
        });
        callerId = ids[0];
        alienId = ids[1];
        ownJobId = ids[2];
        alienJobId = ids[3];
    }

    @AfterEach
    void cleanUp() throws IOException {
        clearCookies();
        MessageSearchTestHooks.setRepository(null);
        for (var name : agentNames) {
            Tx.run(() -> {
                var agent = Agent.findByName(name);
                if (agent != null) AgentService.delete(agent);
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    // --- the operator's form ----------------------------------------------------------------

    @Test
    void theOperatorStartsAJobPastTheAgentCeilingsWithoutChangingSettings() {
        login();
        var before = webScrapeSettings();
        int pages = Tx.run(WebScrapeSettings::jobMaxPages) + 50;

        // .invalid never resolves, so the job fails at once without reaching the network.
        var response = POST("/api/scrape-jobs", "application/json", """
                {"agentId": %d, "url": "https://scrape-api-test.invalid/", "maxPages": %d, "maxDepth": 0,
                 "maxMinutes": 1}""".formatted(callerId, pages));

        assertIsOk(response);
        var job = json(response);
        assertEquals(pages, job.getAsJsonObject("options").get("maxPages").getAsInt(),
                "the operator's own limit is not clamped to the agent ceiling");
        assertTrue(job.get("conversationId").isJsonNull());
        assertEquals(before, webScrapeSettings(), "starting a job writes no setting");

        var id = job.get("id").getAsLong();
        assertEquals(ScrapeJob.State.FAILED, AwaitFixture.await().atMost(Duration.ofSeconds(20))
                .until(() -> Tx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).state), ScrapeJob.State::terminal),
                "the job reads no page and ends");
    }

    @Test
    void anAddressTheAgentHasAddsNoRow() {
        login();

        for (var state : ScrapeJob.State.values()) {
            inState(ownJobId, state);
            var response = POST("/api/scrape-jobs", "application/json",
                    "{\"agentId\": %d, \"url\": \"http://www.SITE.test\"}".formatted(callerId));

            assertEquals(1L, (long) Tx.run(() -> ScrapeJob.count("agent.id = ?1", callerId)), getContent(response));
            assertStatus(409, response);
            var body = json(response);
            assertEquals("scrape_exists", body.get("code").getAsString());
            assertEquals("This agent already has a scrape of that address: scrape job %d.".formatted(ownJobId),
                    body.get("message").getAsString());
            assertEquals(ownJobId, body.getAsJsonObject("scrape").get("id").getAsLong());
            assertEquals(state.name(), body.getAsJsonObject("scrape").get("state").getAsString(), "it is left as it is");
        }
    }

    @Test
    void aStartThatMeetsAnotherOfTheSameAddressAnswersWithThatOne() throws Exception {
        login();
        var body = "{\"agentId\": %d, \"url\": \"https://race.site.test/\"}".formatted(callerId);
        record Race(Long first, CompletableFuture<Http.Response> second) {}

        var race = SeparateTx.run(() -> {
            var first = new ScrapeJob();
            first.agent = Agent.findById(callerId);
            first.url = "http://race.site.test";
            first.options = "{\"url\":\"http://race.site.test\"}";
            first.state = ScrapeJob.State.PAUSED;
            first.save();
            var second = RaceFixture.fork(() -> POST("/api/scrape-jobs", "application/json", body));
            RaceFixture.awaitInsertRunningInto("scrape_job");
            return new Race(first.id, second);
        });
        var response = race.second().get(20, TimeUnit.SECONDS);

        assertStatus(409, response);
        assertEquals(race.first(), json(response).getAsJsonObject("scrape").get("id").getAsLong());
        assertEquals(2L, (long) Tx.run(() -> ScrapeJob.count("agent.id = ?1", callerId)));
    }

    @Test
    void theFormRouteRefusesAnAgent() {
        var response = asAgent(() -> POST(agentRequest(callerId), "/api/scrape-jobs", "application/json",
                "{\"agentId\": %d, \"url\": \"https://site.test/\"}".formatted(callerId)));

        assertStatus(403, response);
        assertTrue(getContent(response).contains("operator_only"), getContent(response));
    }

    @Test
    void aBadFieldIsNamedAndStartsNothing() {
        login();

        var badLimit = POST("/api/scrape-jobs", "application/json",
                "{\"agentId\": %d, \"url\": \"https://site.test/\", \"maxPages\": 0}".formatted(callerId));
        assertStatus(400, badLimit);
        assertEquals("maxPages", json(badLimit).get("field").getAsString());

        var badSelector = POST("/api/scrape-jobs", "application/json", """
                {"agentId": %d, "url": "https://site.test/", "extract": {"x": "div[["}}""".formatted(callerId));
        assertStatus(400, badSelector);
        assertEquals("extract", json(badSelector).get("field").getAsString());

        var noAgent = POST("/api/scrape-jobs", "application/json", "{\"url\": \"https://site.test/\"}");
        assertStatus(400, noAgent);
        assertEquals("agentId", json(noAgent).get("field").getAsString());

        assertEquals(1L, (long) Tx.run(() -> ScrapeJob.count("agent.id = ?1", callerId)),
                "only the seeded job exists");
    }

    // --- run again --------------------------------------------------------------------------

    @Test
    void runAgainRepeatsTheOptionsOfTheLatestVersionAndTheLatestStillOpens() {
        login();
        var id = unreachableJob("{\"url\":\"https://scrape-api-test.invalid/\",\"maxPages\":7,\"maxDepth\":0,"
                + "\"format\":\"text\"}");
        Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            job.options = "{\"url\":\"https://scrape-api-test.invalid/\",\"maxPages\":9}";
            job.save();
        });

        var response = POST("/api/scrape-jobs/" + id + "/run", "application/json", "");

        assertIsOk(response);
        var job = json(response);
        assertEquals("PENDING", job.get("state").getAsString());
        assertEquals(2, job.get("runNumber").getAsInt());
        assertEquals("scrapes/%d/v2".formatted(id), job.get("folder").getAsString());
        assertTrue(job.get("combinedFile").isJsonNull());
        assertEquals(7, job.getAsJsonObject("options").get("maxPages").getAsInt(), "the latest version's, not the last run's");
        assertEquals("text", job.getAsJsonObject("options").get("format").getAsString());
        assertEquals(1, job.get("versionCount").getAsInt());
        assertEquals(1, job.getAsJsonObject("latest").get("number").getAsInt());
        assertEquals("scrapes/%d/v1/combined.txt".formatted(id),
                job.getAsJsonObject("latest").get("combinedFile").getAsString());

        awaitFailed(id);
        assertEquals(List.of(1), numbers(GET("/api/scrape-jobs/" + id + "/versions")), "it read nothing");
        assertEquals(List.of("https://site.test/1"), pageUrls(id, ""));
        assertIsOk(GET("/api/scrape-jobs/" + id + "/download"));
    }

    @Test
    void runAgainTakesOtherOptionsAndTheAddressInAnyFormThatCountsAsTheSame() {
        login();
        var id = unreachableJob("{\"url\":\"https://scrape-api-test.invalid/\"}");
        int pages = Tx.run(WebScrapeSettings::jobMaxPages) + 50;

        var response = POST("/api/scrape-jobs/" + id + "/run", "application/json",
                "{\"url\": \"http://www.scrape-api-test.invalid\", \"maxPages\": %d}".formatted(pages));

        assertIsOk(response);
        assertEquals(pages, json(response).getAsJsonObject("options").get("maxPages").getAsInt());
        assertEquals("http://www.scrape-api-test.invalid", json(response).get("url").getAsString());
        awaitFailed(id);
    }

    @Test
    void runAgainRefusesAnotherAddressABadOptionAScrapeNotEndedAndAnAgent() {
        login();
        var path = "/api/scrape-jobs/" + ownJobId + "/run";

        var other = POST(path, "application/json", "{\"url\": \"https://site.test/other\"}");
        assertStatus(400, other);
        assertEquals("url must be the scrape's own address.", json(other).get("message").getAsString());
        assertEquals("url", json(other).get("field").getAsString());
        var noUrl = POST(path, "application/json", "{}");
        assertStatus(400, noUrl);
        assertEquals("url", json(noUrl).get("field").getAsString());
        var badLimit = POST(path, "application/json", "{\"url\": \"https://site.test/\", \"maxPages\": 0}");
        assertStatus(400, badLimit);
        assertEquals("maxPages", json(badLimit).get("field").getAsString());
        for (var notAnObject : List.of("[]", "{", "1")) {
            assertStatus(400, POST(path, "application/json", notAnObject));
        }
        assertStatus(404, POST("/api/scrape-jobs/" + Long.MAX_VALUE + "/run", "application/json", ""));
        for (var state : List.of(ScrapeJob.State.PENDING, ScrapeJob.State.RUNNING, ScrapeJob.State.PAUSED,
                ScrapeJob.State.INTERRUPTED)) {
            inState(ownJobId, state);
            var refused = POST(path, "application/json", "");
            assertStatus(409, refused);
            assertEquals("Scrape job %d has not ended (%s).".formatted(ownJobId, state),
                    json(refused).get("message").getAsString());
        }
        inState(ownJobId, ScrapeJob.State.SUCCEEDED);

        var agent = asAgent(() -> POST(agentRequest(callerId), path, "application/json", ""));
        assertStatus(403, agent);
        assertTrue(getContent(agent).contains("operator_only"), getContent(agent));
        assertEquals(1, (int) Tx.run(() -> ScrapeJob.<ScrapeJob>findById(ownJobId).runNumber));
    }

    @Test
    void runAgainThroughAPlanWhoseCredentialsAreGoneIsRefused() {
        login();
        var id = unreachableJob("{\"url\":\"https://scrape-api-test.invalid/\","
                + "\"proxy\":{\"provider\":\"dataimpulse\",\"plan\":\"mobile\"}}");
        var config = new ScrapeConfigGuard();
        try {
            DataImpulsePlans.PLANS.keySet().forEach(plan -> config.delete(DataImpulsePlans.loginKey(plan)));

            var response = POST("/api/scrape-jobs/" + id + "/run", "application/json", "");

            assertStatus(409, response);
            assertEquals("The scrape cannot run again: the DataImpulse Mobile plan has no saved login and password; "
                    + "no DataImpulse plan has credentials saved.", json(response).get("message").getAsString());
            assertEquals(1, (int) Tx.run(() -> ScrapeJob.<ScrapeJob>findById(id).runNumber));
        } finally {
            config.restore();
        }
    }

    // --- versions ---------------------------------------------------------------------------

    @Test
    void theVersionAtTheTopIsWhatThePagesTheDownloadAndAnAgentGet() throws IOException {
        login();
        runAgain(ownJobId, 2);
        assertEquals(List.of(2, 1), numbers(GET("/api/scrape-jobs/" + ownJobId + "/versions")));
        assertEquals(2, pageUrls(ownJobId, "").size());
        assertEquals(3, pageUrls(ownJobId, "&version=1").size());
        assertEquals("# Page 1 of run 2", firstPage(ownJobId, ""));
        assertEquals("# Page 1", firstPage(ownJobId, "&version=1"));

        var moved = move(ownJobId, 1, "{\"to\": 0, \"order\": [2, 1]}");

        assertIsOk(moved);
        assertEquals(List.of(1, 2), numbers(moved));
        assertEquals(List.of(1, 2), numbers(GET("/api/scrape-jobs/" + ownJobId + "/versions")));
        assertEquals("# Page 1", firstPage(ownJobId, ""));
        var download = GET("/api/scrape-jobs/" + ownJobId + "/download");
        assertEquals("attachment; filename=\"scrape-%d-v1.md\"".formatted(ownJobId),
                download.getHeader("Content-Disposition"));
        assertTrue(Files.readString(((File) download.direct).toPath()).startsWith("Scraped 3 pages"));
        var earlier = GET("/api/scrape-jobs/" + ownJobId + "/download?version=2");
        assertEquals("attachment; filename=\"scrape-%d-v2.md\"".formatted(ownJobId),
                earlier.getHeader("Content-Disposition"));

        var agents = asAgent(() -> GET(agentRequest(callerId), "/api/scrape-jobs/" + ownJobId));
        assertEquals("scrapes/%d/v1".formatted(ownJobId),
                json(agents).getAsJsonObject("latest").get("folder").getAsString());
        assertEquals(3, json(asAgent(() -> GET(agentRequest(callerId), "/api/scrape-jobs/" + ownJobId + "/pages")),
                JsonArray.class).size());
    }

    @Test
    void aVersionSaysWhatItReadAndWithWhat() {
        login();
        runAgain(ownJobId, 2);

        var versions = json(GET("/api/scrape-jobs/" + ownJobId + "/versions"), JsonArray.class);

        var first = versions.get(1).getAsJsonObject();
        assertFalse(first.get("latest").getAsBoolean());
        assertTrue(versions.get(0).getAsJsonObject().get("latest").getAsBoolean());
        assertEquals("SUCCEEDED", first.get("state").getAsString());
        assertEquals(3, first.get("pagesFetched").getAsInt());
        assertEquals("scrapes/%d/v1".formatted(ownJobId), first.get("folder").getAsString());
        assertEquals("scrapes/%d/v1/combined.md".formatted(ownJobId), first.get("combinedFile").getAsString());
        assertFalse(first.get("filesMissing").getAsBoolean());
        assertEquals("https://site.test/", first.getAsJsonObject("options").get("url").getAsString());
        assertTrue(first.get("formerId").isJsonNull());
        assertFalse(first.get("askedAt").isJsonNull());
    }

    @Test
    void aVersionWhoseFilesAreGoneSaysSoAndKeepsItsPages() throws IOException {
        login();
        var folder = Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(ownJobId);
            return AgentService.workspacePath(job.agent.name).resolve(job.runFolder());
        });
        deleteTree(folder);

        var version = json(GET("/api/scrape-jobs/" + ownJobId + "/versions"), JsonArray.class).get(0).getAsJsonObject();

        assertTrue(version.get("filesMissing").getAsBoolean());
        assertTrue(version.get("combinedFile").isJsonNull());
        assertEquals(3, pageUrls(ownJobId, "").size());
        var download = GET("/api/scrape-jobs/" + ownJobId + "/download");
        assertStatus(404, download);
        assertEquals("The combined file of version 1 of scrape job %d is gone.".formatted(ownJobId),
                json(download).get("message").getAsString());
    }

    @Test
    void aMoveThatDoesNotFitIsRefused() {
        login();
        runAgain(ownJobId, 2);

        var stale = move(ownJobId, 1, "{\"to\": 0, \"order\": [1, 2]}");
        assertStatus(409, stale);
        assertEquals("scrape_versions_changed", json(stale).get("code").getAsString());
        var outside = move(ownJobId, 1, "{\"to\": 2, \"order\": [2, 1]}");
        assertStatus(400, outside);
        assertEquals("to must be from 0 to 1", json(outside).get("message").getAsString());
        for (var bad : List.of("", "{}", "{\"to\": 0}", "{\"order\": [2, 1]}")) {
            var refused = move(ownJobId, 1, bad);
            assertStatus(400, refused);
            assertEquals("A move needs to and order.", json(refused).get("message").getAsString());
        }
        var words = move(ownJobId, 1, "{\"to\": 0, \"order\": [\"a\"]}");
        assertStatus(400, words);
        assertEquals("order lists version numbers.", json(words).get("message").getAsString());
        var gone = move(ownJobId, 3, "{\"to\": 0, \"order\": [2, 1]}");
        assertStatus(404, gone);
        assertEquals("Scrape job %d has no version 3.".formatted(ownJobId), json(gone).get("message").getAsString());
        assertStatus(404, move(ownJobId, "two", "{\"to\": 0, \"order\": [2, 1]}"));
        assertEquals(List.of(2, 1), numbers(GET("/api/scrape-jobs/" + ownJobId + "/versions")));
    }

    @Test
    void oneVersionCanBeDeletedButNotTheOnlyOne() {
        login();
        runAgain(ownJobId, 2);

        var deleted = DELETE("/api/scrape-jobs/" + ownJobId + "/versions/2");
        assertIsOk(deleted);
        assertEquals(List.of(1), numbers(deleted));
        assertTrue(json(deleted, JsonArray.class).get(0).getAsJsonObject().get("latest").getAsBoolean());

        var only = DELETE("/api/scrape-jobs/" + ownJobId + "/versions/1");
        assertStatus(409, only);
        assertEquals("Version 1 is the only version of scrape job %d; delete the scrape instead.".formatted(ownJobId),
                json(only).get("message").getAsString());
        assertStatus(404, DELETE("/api/scrape-jobs/" + ownJobId + "/versions/2"));
        assertEquals(3, pageUrls(ownJobId, "").size());
        for (var read : List.of("/pages", "/download")) {
            var gone = GET("/api/scrape-jobs/" + ownJobId + read + "?version=2");
            assertStatus(404, gone);
            assertEquals("Scrape job %d has no version 2.".formatted(ownJobId), json(gone).get("message").getAsString(),
                    "deleted, though the scrape's last run was its");
        }
    }

    @Test
    void aScrapeAnUpgradeGaveNoVersionStillOpens() {
        login();
        Tx.run(() -> ScrapeJobVersion.delete("job.id = ?1", ownJobId));

        for (var version : List.of("", "&version=1")) assertEquals(3, pageUrls(ownJobId, version).size(), version);
        assertEquals("# Page 1", firstPage(ownJobId, ""));
        assertIsOk(GET("/api/scrape-jobs/" + ownJobId + "/download?version=1"));
    }

    @Test
    void anAgentReadsTheVersionsOfItsOwnScrapesAndChangesNone() {
        var own = "/api/scrape-jobs/" + ownJobId + "/versions";
        assertEquals(List.of(1), numbers(asAgent(() -> GET(agentRequest(callerId), own))));
        var alien = asAgent(() -> GET(agentRequest(callerId), "/api/scrape-jobs/" + alienJobId + "/versions"));
        assertStatus(403, alien);
        assertTrue(getContent(alien).contains(AGENT_SCOPE), getContent(alien));

        for (var refused : List.of(
                asAgent(() -> POST(agentRequest(callerId), own + "/1/move", "application/json",
                        "{\"to\": 0, \"order\": [1]}")),
                asAgent(() -> DELETE(agentRequest(callerId), own + "/1")))) {
            assertStatus(403, refused);
            assertTrue(getContent(refused).contains("operator_only"), getContent(refused));
        }
    }

    @Test
    void aVersionThatIsNotThereIsNotFoundAndTheRunGoingOnOpensByItsNumber() {
        login();
        var unknown = GET("/api/scrape-jobs/" + ownJobId + "/pages?version=2");
        assertStatus(404, unknown);
        assertEquals("Scrape job %d has no version 2.".formatted(ownJobId), json(unknown).get("message").getAsString());
        assertStatus(404, GET("/api/scrape-jobs/" + ownJobId + "/download?version=2"));

        Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(ownJobId);
            job.runNumber = 2;
            job.folder = "scrapes/%d/v2".formatted(ownJobId);
            job.state = ScrapeJob.State.PAUSED;
            job.save();
        });

        assertEquals(List.of(), pageUrls(ownJobId, "&version=2"));
        assertEquals(3, pageUrls(ownJobId, "").size(), "the latest version opens while another run goes on");
        assertIsOk(GET("/api/scrape-jobs/" + ownJobId + "/download"));
        var early = GET("/api/scrape-jobs/" + ownJobId + "/download?version=2");
        assertStatus(404, early);
        assertEquals("Scrape job %d has no combined file yet; it is written when the run ends.".formatted(ownJobId),
                json(early).get("message").getAsString());
    }

    @Test
    void theIdOfAScrapeAnUpgradeMergedOpensTheOneItIsInAndChangesNothing() {
        login();
        var former = Tx.run(() -> {
            ScrapeJob merged = finishedJob(Agent.findById(callerId), "https://merged.site.test/", 1);
            merged.delete();
            ScrapeJobVersion first = ScrapeJobVersion.find("job.id = ?1", ownJobId).first();
            first.formerJobId = merged.id;
            first.save();
            return merged.id;
        });

        assertEquals(ownJobId, json(GET("/api/scrape-jobs/" + former)).get("id").getAsLong());
        assertEquals(List.of(1), numbers(GET("/api/scrape-jobs/" + former + "/versions")));
        assertEquals(3, pageUrls(former, "").size());
        assertIsOk(GET("/api/scrape-jobs/" + former + "/download"));
        assertStatus(404, DELETE("/api/scrape-jobs/" + former));
        assertStatus(404, POST("/api/scrape-jobs/" + former + "/run", "application/json", ""));
        assertStatus(404, move(former, 1, "{\"to\": 0, \"order\": [1]}"));
        var alien = asAgent(() -> GET(agentRequest(alienId), "/api/scrape-jobs/" + former));
        assertStatus(403, alien);
    }

    @Test
    void theScrapeLastAskedToRunComesFirst() {
        login();
        var later = Tx.run(() -> finishedJob(Agent.findById(callerId), "https://later.site.test/", 1).id);
        var path = "/api/scrape-jobs?agentId=" + callerId;
        assertEquals(List.of(later, ownJobId), ids(GET(path)));

        Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(ownJobId);
            job.askedAt = AppClock.now().plusSeconds(1);
            job.save();
        });

        assertEquals(List.of(ownJobId, later), ids(GET(path)));
    }

    // --- one agent, its own jobs ------------------------------------------------------------

    @Test
    void anAgentListsOnlyItsOwnJobs() {
        var response = asAgent(() -> GET(agentRequest(callerId), "/api/scrape-jobs?agentId=" + alienId));

        assertIsOk(response);
        var ids = new ArrayList<Long>();
        json(response, JsonArray.class).forEach(e -> ids.add(e.getAsJsonObject().get("id").getAsLong()));
        assertTrue(ids.contains(ownJobId), ids.toString());
        assertFalse(ids.contains(alienJobId), "the agent filter is pinned to the caller: " + ids);
    }

    @Test
    void anAgentReachesItsOwnJobAndNotAnotherAgents() {
        var ownPage = Tx.run(() -> ((ScrapeJobPage) ScrapeJobPage.find("job.id = ?1 ORDER BY pageIndex", ownJobId)
                .first()).id);
        var alienPage = Tx.run(() -> ((ScrapeJobPage) ScrapeJobPage.find("job.id = ?1", alienJobId).first()).id);

        for (var path : List.of("", "/pages", "/pages/" + ownPage + "/content", "/download")) {
            var own = asAgent(() -> GET(agentRequest(callerId), "/api/scrape-jobs/" + ownJobId + path));
            assertIsOk(own);
        }
        for (var path : List.of("", "/pages", "/pages/" + alienPage + "/content", "/download")) {
            var alien = asAgent(() -> GET(agentRequest(callerId), "/api/scrape-jobs/" + alienJobId + path));
            assertStatus(403, alien);
            assertTrue(getContent(alien).contains(AGENT_SCOPE), path + ": " + getContent(alien));
        }
        for (var action : List.of("/cancel", "/pause", "/resume")) {
            var refused = asAgent(() -> POST(agentRequest(callerId), "/api/scrape-jobs/" + alienJobId + action,
                    "application/json", "{}"));
            assertStatus(403, refused);
        }
        var delete = asAgent(() -> DELETE(agentRequest(callerId), "/api/scrape-jobs/" + alienJobId));
        assertStatus(403, delete);
        assertNotNull(Tx.run(() -> ScrapeJob.findById(alienJobId)), "a refused delete deletes nothing");
    }

    @Test
    void anUnstampedBearerIsNotTreatedAsAnyAgent() {
        var response = asAgent(() -> GET(bareBearerRequest(), "/api/scrape-jobs"));
        assertStatus(403, response);
    }

    // --- reading a job ----------------------------------------------------------------------

    @Test
    void pagesComeInOrderAfterTheCursor() {
        login();
        var response = GET("/api/scrape-jobs/" + ownJobId + "/pages?after=1");

        assertIsOk(response);
        var indexes = new ArrayList<Integer>();
        json(response, JsonArray.class).forEach(e -> indexes.add(e.getAsJsonObject().get("index").getAsInt()));
        assertEquals(List.of(2, 3), indexes);
    }

    @Test
    void aPageAndTheCombinedFileCanBeRead() throws IOException {
        login();
        var page = Tx.run(() -> ((ScrapeJobPage) ScrapeJobPage.find("job.id = ?1 AND pageIndex = 2", ownJobId)
                .first()).id);

        var content = GET("/api/scrape-jobs/" + ownJobId + "/pages/" + page + "/content");
        assertIsOk(content);
        assertEquals("# Page 2", json(content).get("content").getAsString());
        assertEquals("markdown", json(content).get("format").getAsString());

        var download = GET("/api/scrape-jobs/" + ownJobId + "/download");
        assertIsOk(download);
        assertEquals("attachment; filename=\"scrape-%d-v1.md\"".formatted(ownJobId),
                download.getHeader("Content-Disposition"));
        // Served from disk, so the body is the file rather than bytes the test harness captured.
        assertTrue(download.direct instanceof File, "the file is served as it is on disk");
        assertTrue(Files.readString(((File) download.direct).toPath()).contains("# Page 3"));
    }

    @Test
    void aFinishedJobCannotBeStoppedPausedOrResumedButCanBeDeleted() {
        for (var action : List.of("/cancel", "/pause", "/resume")) {
            var refused = asAgent(() -> POST(agentRequest(callerId), "/api/scrape-jobs/" + ownJobId + action,
                    "application/json", "{}"));
            assertStatus(409, refused);
        }

        var delete = asAgent(() -> DELETE(agentRequest(callerId), "/api/scrape-jobs/" + ownJobId));
        assertIsOk(delete);
        assertNull(Tx.run(() -> ScrapeJob.findById(ownJobId)));
        assertEquals(0L, (long) Tx.run(() -> ScrapeJobPage.count("job.id = ?1", ownJobId)));
    }

    // --- the search of a scrape's pages (JF-1830) -------------------------------------------

    @Test
    void theOperatorMakesAScrapeSearchableSearchesItAndSwitchesItOff() {
        login();
        try (var _ = searchIndex()) {
            assertTrue(json(GET(path(ownJobId, ""))).get("index").isJsonNull());

            assertIsOk(POST(path(ownJobId, "/index"), "application/json", ""));
            awaitIndex(ownJobId, "{\"state\":\"INDEXED\",\"version\":1,\"pages\":3,\"leftOut\":0,\"error\":null}");

            var second = pageId(ownJobId, 1, 2);
            assertEquals("""
                    {"version":1,"hits":[{"pageId":%d,"pageIndex":2,"url":"https://site.test/2","snippet":"# Page 2"}],\
                    "filesGone":0,"more":false}""".formatted(second), searched(ownJobId, "q=page+2"));
            assertEquals("{\"version\":1,\"hits\":[],\"filesGone\":0,\"more\":false}", searched(ownJobId, "q=walrus"));
            assertEquals("{\"version\":1,\"hits\":[],\"filesGone\":0,\"more\":false}", searched(ownJobId, ""));

            assertTrue(json(DELETE(path(ownJobId, "/index"))).get("index").isJsonNull());
            var off = GET(path(ownJobId, "/search?q=page"));
            assertStatus(409, off);
            assertEquals("Scrape job %d is not indexed.".formatted(ownJobId), json(off).get("message").getAsString());
            assertEquals(3, pageUrls(ownJobId, "").size(), "its pages stay");
        }
    }

    @Test
    void deletingAScrapeFromItsPageTakesItsPagesOutOfTheIndex() {
        login();
        try (var _ = searchIndex()) {
            for (var id : List.of(ownJobId, alienJobId)) assertIsOk(POST(path(id, "/index"), "application/json", ""));
            awaitIndex(ownJobId, "{\"state\":\"INDEXED\",\"version\":1,\"pages\":3,\"leftOut\":0,\"error\":null}");
            awaitIndex(alienJobId, "{\"state\":\"INDEXED\",\"version\":1,\"pages\":1,\"leftOut\":0,\"error\":null}");
            assertEquals(4, LuceneIndexer.docCount(Scope.SCRAPE_PAGE));

            assertIsOk(DELETE(path(ownJobId, "")));

            AwaitFixture.await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                    assertEquals(1, LuceneIndexer.docCount(Scope.SCRAPE_PAGE), "the other scrape's page alone"));
            assertEquals(List.of(), indexNames(ownJobId));
            assertEquals(1, indexNames(alienJobId).size());
            assertStatus(404, GET(path(ownJobId, "/search?q=page")));
        }
    }

    @Test
    void aSearchReturnsNoMorePagesThanAskedForAndSaysWhetherMoreMatch() {
        login();
        try (var _ = searchIndex()) {
            assertIsOk(POST(path(ownJobId, "/index"), "application/json", ""));
            awaitIndex(ownJobId, "{\"state\":\"INDEXED\",\"version\":1,\"pages\":3,\"leftOut\":0,\"error\":null}");

            assertEquals(List.of(2, true), countAndMore("q=page&limit=2"));
            assertEquals(List.of(3, false), countAndMore("q=page&limit=3"));
            assertEquals(List.of(3, false), countAndMore("q=page&limit=0"));
            assertEquals(List.of(3, false), countAndMore("q=page&limit=100000"));
        }
    }

    @Test
    void aScrapeWithoutAVersionIsNotMadeSearchableAndOneBeingIndexedIsNotSearchedYet() {
        login();
        var empty = Tx.run(() -> {
            var job = new ScrapeJob();
            job.agent = Agent.findById(callerId);
            job.url = "https://empty.site.test/";
            job.options = "{\"url\":\"https://empty.site.test/\"}";
            job.state = ScrapeJob.State.FAILED;
            job.save();
            return job.id;
        });

        var refused = POST(path(empty, "/index"), "application/json", "");
        assertStatus(409, refused);
        assertEquals("Scrape job %d has no version yet, so there are no pages to index.".formatted(empty),
                json(refused).get("message").getAsString());
        assertStatus(404, POST(path(-1L, "/index"), "application/json", ""));
        assertStatus(404, DELETE(path(-1L, "/index")));
        assertStatus(404, GET(path(-1L, "/search?q=page")));

        // The index stays closed in this test, so what was asked for waits.
        var indexing = POST(path(ownJobId, "/index"), "application/json", "");
        assertIsOk(indexing);
        assertEquals("{\"state\":\"INDEXING\",\"version\":null,\"pages\":0,\"leftOut\":0,\"error\":null}",
                json(indexing).get("index").toString());
        var early = GET(path(ownJobId, "/search?q=page"));
        assertStatus(409, early);
        assertEquals("Scrape job %d is not indexed yet.".formatted(ownJobId), json(early).get("message").getAsString());
    }

    @Test
    void noAgentReachesTheSearchOfAScrapeThroughTheApiItsOwnerAndMainIncluded() {
        var main = Tx.run(ConversationTagToolTest::mainAgent);
        try (var _ = searchIndex()) {
            login();
            assertIsOk(POST(path(ownJobId, "/index"), "application/json", ""));
            awaitIndex(ownJobId, "{\"state\":\"INDEXED\",\"version\":1,\"pages\":3,\"leftOut\":0,\"error\":null}");
            clearCookies();

            for (var agent : List.of(callerId, alienId, main.id)) {
                for (var refused : List.of(
                        asAgent(() -> GET(agentRequest(agent), path(ownJobId, "/search?q=page"))),
                        asAgent(() -> POST(agentRequest(agent), path(ownJobId, "/index"), "application/json", "")),
                        asAgent(() -> DELETE(agentRequest(agent), path(ownJobId, "/index"))))) {
                    assertStatus(403, refused);
                    assertTrue(getContent(refused).contains("operator_only"), getContent(refused));
                }
            }
            login();
            assertEquals(List.of(3, false), countAndMore("q=page"), "a refused switch switches nothing off");
        }
    }

    // --- helpers ----------------------------------------------------------------------------

    private static String path(Long id, String rest) {
        return "/api/scrape-jobs/" + id + rest;
    }

    /** This test JVM's own index, open until the lease closes. */
    @MustBeClosed
    private static LuceneTestIndex.Lease searchIndex() {
        MessageSearchTestHooks.setRepository(new DirectLuceneMessageSearchRepository());
        return LuceneTestIndex.openLease();
    }

    private static void awaitIndex(Long id, String wanted) {
        AwaitFixture.await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertEquals(wanted, json(GET(path(id, ""))).get("index").toString()));
    }

    private static String searched(Long id, String query) {
        var response = GET(path(id, "/search?" + query));
        assertIsOk(response);
        return getContent(response);
    }

    /** The pages the index itself names for a scrape, whatever the database says of them. */
    private static List<Long> indexNames(Long id) {
        try {
            return new DirectLuceneMessageSearchRepository().searchScrapePageIds(List.of(id), "page", 10);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private List<Object> countAndMore(String query) {
        var found = JsonParser.parseString(searched(ownJobId, query)).getAsJsonObject();
        return List.of(found.getAsJsonArray("hits").size(), found.get("more").getAsBoolean());
    }

    private static Long pageId(Long id, int version, int index) {
        return Tx.run(() -> ((ScrapeJobPage) ScrapeJobPage.find("job.id = ?1 AND runNumber = ?2 AND pageIndex = ?3", id,
                version, index).first()).id);
    }

    private static Agent agentNamed(String name) {
        var agent = new Agent();
        agent.name = name;
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.enabled = true;
        agent.save();
        return agent;
    }

    /** A job that has already ended, with {@code pages} pages written and its combined file in place. */
    private static ScrapeJob finishedJob(Agent agent, int pages) {
        return finishedJob(agent, "https://site.test/", pages);
    }

    private static ScrapeJob finishedJob(Agent agent, String url, int pages) {
        return finishedJob(agent, url, "{\"url\":\"%s\"}".formatted(url), pages);
    }

    private static ScrapeJob finishedJob(Agent agent, String url, String options, int pages) {
        var job = new ScrapeJob();
        job.agent = agent;
        job.url = url;
        job.options = GsonHolder.GSON.toJson(ScrapeJobRequest.forOperator(
                JsonParser.parseString(options).getAsJsonObject()).toJson());
        job.state = ScrapeJob.State.SUCCEEDED;
        job.pagesRead = pages;
        job.pagesFetched = pages;
        job.pagesDiscovered = pages;
        job.startedAt = AppClock.now();
        job.completedAt = AppClock.now();
        job.save();
        ended(job);
        return job;
    }

    /** Runs {@code job} once more, as a run that read {@code pages} pages and finished. */
    private static void ranAgain(ScrapeJob job, int pages) {
        job.runNumber++;
        job.pagesRead = pages;
        job.pagesFetched = pages;
        JPA.em().createQuery("UPDATE ScrapeJobVersion v SET v.place = v.place + 1 WHERE v.job = :job")
                .setParameter("job", job).executeUpdate();
        ended(job);
    }

    /** The files, page rows and version the last run of {@code job} leaves. */
    private static void ended(ScrapeJob job) {
        job.folder = "scrapes/%d/v%d".formatted(job.id, job.runNumber);
        job.save();
        var format = ScrapeJobRequest.fromJson(job.options).output().format();
        var again = job.runNumber == 1 ? "" : " of run " + job.runNumber;
        var combined = new StringBuilder("Scraped ").append(job.pagesRead).append(" pages\n");
        IntStream.rangeClosed(1, job.pagesRead).forEach(i -> {
            var file = ScrapeJobFiles.pageFile(job.folder, i, format);
            AgentService.writeWorkspaceFile(job.agent.name, file, "# Page " + i + again);
            var page = new ScrapeJobPage();
            page.job = job;
            page.runNumber = job.runNumber;
            page.pageIndex = i;
            page.url = "https://site.test/" + i;
            page.servedBy = ScrapeRung.PLAIN;
            page.outcome = ScrapeJobPage.Outcome.FETCHED;
            page.chars = 8;
            page.file = file;
            page.fetchedAt = AppClock.now();
            page.save();
            combined.append("\n\n## ").append(page.url).append("\n\n# Page ").append(i).append(again);
        });
        AgentService.writeWorkspaceFile(job.agent.name, ScrapeJobFiles.combinedFile(job.folder, format), combined.toString());
        ScrapeJobVersion.ofLastRun(job).save();
    }

    /** A finished job whose next run ends at once: .invalid never resolves, so no site is reached. */
    private Long unreachableJob(String options) {
        return Tx.run(() -> finishedJob(Agent.findById(callerId), "https://scrape-api-test.invalid/", options, 1).id);
    }

    private static void awaitFailed(Long id) {
        assertEquals(ScrapeJob.State.FAILED, AwaitFixture.await().atMost(Duration.ofSeconds(20))
                .until(() -> Tx.run(() -> ScrapeJob.<ScrapeJob>findById(id).state), ScrapeJob.State::terminal));
    }

    private static void inState(Long id, ScrapeJob.State state) {
        Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            job.state = state;
            job.save();
        });
    }

    private static void runAgain(Long id, int pages) {
        Tx.run(() -> ranAgain(ScrapeJob.findById(id), pages));
    }

    private static Http.Response move(Long id, Object number, String body) {
        return POST("/api/scrape-jobs/%d/versions/%s/move".formatted(id, number), "application/json", body);
    }

    private static List<Integer> numbers(Http.Response response) {
        assertIsOk(response);
        return json(response, JsonArray.class).asList().stream()
                .map(version -> version.getAsJsonObject().get("number").getAsInt()).toList();
    }

    private static List<Long> ids(Http.Response response) {
        assertIsOk(response);
        return json(response, JsonArray.class).asList().stream()
                .map(job -> job.getAsJsonObject().get("id").getAsLong()).toList();
    }

    private static List<String> pageUrls(Long id, String query) {
        var response = GET("/api/scrape-jobs/" + id + "/pages?limit=50" + query);
        assertIsOk(response);
        return json(response, JsonArray.class).asList().stream()
                .map(page -> page.getAsJsonObject().get("url").getAsString()).toList();
    }

    private static String firstPage(Long id, String query) {
        var pages = json(GET("/api/scrape-jobs/" + id + "/pages?limit=50" + query), JsonArray.class);
        var page = pages.get(0).getAsJsonObject().get("id").getAsLong();
        return json(GET("/api/scrape-jobs/" + id + "/pages/" + page + "/content")).get("content").getAsString();
    }

    private static Map<String, String> webScrapeSettings() {
        return Tx.run(() -> {
            var settings = new TreeMap<String, String>();
            List<Config> rows = Config.find("from Config c where c.key LIKE ?1", "web_scrape.%").fetch();
            rows.forEach(row -> settings.put(row.key, row.value));
            return settings;
        });
    }

    private void login() {
        clearCookies();
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    private static JsonObject json(Http.Response response) {
        return json(response, JsonObject.class);
    }

    private static <T> T json(Http.Response response, Class<T> type) {
        return GsonHolder.GSON.fromJson(getContent(response), type);
    }

    private static Http.Request agentRequest(Long agentId) {
        var request = bareBearerRequest();
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
        return request;
    }

    private static Http.Request bareBearerRequest() {
        var request = newRequest();
        var token = AuthFixture.seedBearerToken();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + token));
        return request;
    }

    /** A bearer call leaves an agent-principal cookie in the JVM-global jar; clear it so no sibling inherits it. */
    private Http.Response asAgent(Supplier<Http.Response> call) {
        try {
            return call.get();
        } finally {
            clearCookies();
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
