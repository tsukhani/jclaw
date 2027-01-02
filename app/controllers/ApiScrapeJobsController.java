package controllers;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import models.Agent;
import models.ScrapeJob;
import models.ScrapeJobIndex;
import models.ScrapeJobPage;
import models.ScrapeJobVersion;
import org.jspecify.annotations.Nullable;
import play.mvc.Controller;
import play.mvc.With;
import services.scrape.ScrapeAddress;
import services.scrape.ScrapeIndex;
import services.scrape.ScrapeJobFiles;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeVersions;
import tools.scrape.DataImpulsePlans;
import tools.scrape.ScrapeJobRequest;
import tools.scrape.ScrapeOutput;
import utils.ApiResponses;
import utils.JpqlFilter;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Background scrape jobs (JCLAW-1272): start one from the operator's form, watch it, read its pages,
 * download the combined file, stop it, run it again, delete it. An agent starts a job through
 * {@code web_scrape} rather than here, and reaches only its own jobs; {@code main} reaches every agent's.
 *
 * <p>Each run that read a page is a version of its scrape (JF-1829), in an order the operator can change; the
 * first is the latest, whose pages and file open unless the request names another. What only reads a scrape
 * also answers to the id of one that an upgrade merged into it, which old chats and links still name.
 */
@With(AuthCheck.class)
public class ApiScrapeJobsController extends Controller {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int DEFAULT_PAGE_LIMIT = 100;
    private static final int MAX_PAGE_LIMIT = 500;
    /** Names the form field a 400 is about, beside the message, so the form can mark that field. */
    private static final String FIELD = "field";
    /** Holds the scrape a 409 is about, so the form can offer to run that one again. */
    private static final String SCRAPE = "scrape";
    private static final String AGENT_ID = "agentId";
    private static final String STATE = "state";
    private static final String URL = "url";
    private static final String SEARCH_REASON = "an agent searches the scrapes it owns through scrape_search, and main no others'";

    /**
     * The run going on, or the last one, beside the latest version, which is what the scrape's page and its download
     * open. A first run that has not ended, and one that read no page, have no version.
     *
     * @param options        the request the run goes by, as {@code web_scrape} arguments
     * @param combinedFile   the workspace path of the file combining every page of the run, once it exists
     * @param runtimeSeconds time the run has spent running, its pauses left out; what its time limit counts
     * @param interruptions  times a stopped app left the run going since it was last resumed
     * @param egress         where the run went out, a proxy's URL or {@code "direct"}; null for one from
     *                       before that was recorded
     * @param createdAt      when the scrape was first asked for
     * @param askedAt        when this run was asked for
     * @param runNumber      the number its version has or will have; not the count of versions, since a run that
     *                       read nothing leaves none and keeps its number
     * @param index          how far the search of its pages is; null while the operator has it off
     */
    public record ScrapeJobView(Long id, Long agentId, String agentName, @Nullable Long conversationId,
                                String url, String state, int pagesRead, int pagesFetched, int pagesDiscovered,
                                @Nullable String stopReason, @Nullable String errorMessage, @Nullable String summary,
                                String folder, @Nullable String combinedFile, JsonObject options,
                                long runtimeSeconds, int interruptions, @Nullable List<String> egress,
                                String createdAt, String askedAt, @Nullable String startedAt,
                                @Nullable String completedAt, int runNumber, long versionCount,
                                @Nullable ScrapeVersionView latest, @Nullable ScrapeIndexView index) {

        static ScrapeJobView of(ScrapeJob job) {
            return of(List.of(job)).getFirst();
        }

        static List<ScrapeJobView> of(List<ScrapeJob> jobs) {
            var ids = jobs.stream().map(job -> job.id).toList();
            var latest = ScrapeVersions.latestOf(ids);
            var counts = ScrapeVersions.countsOf(ids);
            var indexes = ScrapeIndex.ofScrapes(ids);
            return jobs.stream().map(job -> of(job, latest.get(job.id), counts.getOrDefault(job.id, 0L), indexes.get(job.id)))
                    .toList();
        }

        private static ScrapeJobView of(ScrapeJob job, @Nullable ScrapeJobVersion latest, long versionCount,
                                        @Nullable ScrapeJobIndex index) {
            return new ScrapeJobView(job.id, job.agent.id, job.agent.name,
                    job.conversation == null ? null : job.conversation.id,
                    job.url, job.state.name(), job.pagesRead, job.pagesFetched, job.pagesDiscovered,
                    job.stopReason, job.errorMessage, job.summary, job.runFolder(),
                    ScrapeJobFiles.combinedIfThere(job.agent.name, job.runFolder(), formatOf(job.options)),
                    JsonParser.parseString(job.options).getAsJsonObject(),
                    job.runtimeMillis / 1000, job.interruptions, job.egressRoutes(),
                    job.createdAt.toString(), job.runAskedAt().toString(), iso(job.startedAt), iso(job.completedAt),
                    job.runNumber, versionCount,
                    latest == null ? null : ScrapeVersionView.of(job.agent.name, latest),
                    index == null ? null : ScrapeIndexView.of(index));
        }
    }

    public enum IndexState {
        /** The latest version is waiting its turn or being read, and no search of the scrape finds anything. */
        INDEXING,
        INDEXED,
        /** It could not be indexed; the next start tries again, and so does asking for it again. */
        FAILED
    }

    /**
     * @param version the version a search reads, the latest; null unless {@code INDEXED}
     * @param pages   the pages of it a search reads
     * @param leftOut its pages whose file was gone from the workspace, or could not be read, when it was indexed
     * @param error   why it could not be indexed
     */
    public record ScrapeIndexView(IndexState state, @Nullable Integer version, int pages, int leftOut, @Nullable String error) {

        static ScrapeIndexView of(ScrapeJobIndex index) {
            if (index.version != null) {
                return new ScrapeIndexView(IndexState.INDEXED, index.version, index.pages, index.leftOut, null);
            }
            return new ScrapeIndexView(index.error == null ? IndexState.INDEXING : IndexState.FAILED, null, 0, 0, index.error);
        }
    }

    /**
     * @param pageIndex the page's place in the order the run read them, as the page listing has it
     * @param snippet   the page's text around the first word that matches
     */
    public record ScrapeSearchHit(Long pageId, int pageIndex, String url, String snippet) {}

    /**
     * @param version   the version searched, the latest
     * @param hits      the best match first
     * @param filesGone pages that matched and are left out, because their file was deleted since they were indexed
     * @param more      whether pages beyond {@code hits} match too
     */
    public record ScrapeSearchResult(int version, List<ScrapeSearchHit> hits, int filesGone, boolean more) {}

    /**
     * @param number       counts the scrape's runs from 1; it stays the same wherever the version is moved
     * @param combinedFile the workspace path of the file combining its pages; null when it is gone
     * @param filesMissing whether its folder has no file left, though it read pages; its page records are still there
     * @param egress       as on {@link ScrapeJobView}
     * @param formerId     the id of the scrape it was before an upgrade made one scrape of each address; else null
     */
    public record ScrapeVersionView(int number, boolean latest, String state, int pagesRead, int pagesFetched,
                                    int pagesDiscovered, @Nullable String stopReason, @Nullable String errorMessage,
                                    @Nullable String summary, String folder, @Nullable String combinedFile,
                                    boolean filesMissing, JsonObject options, long runtimeSeconds,
                                    @Nullable List<String> egress, String askedAt, @Nullable String startedAt,
                                    @Nullable String completedAt, @Nullable Long formerId) {

        static ScrapeVersionView of(String agentName, ScrapeJobVersion version) {
            return new ScrapeVersionView(version.number, version.isLatest(), version.state.name(), version.pagesRead,
                    version.pagesFetched, version.pagesDiscovered, version.stopReason, version.errorMessage,
                    version.summary, version.folder,
                    ScrapeJobFiles.combinedIfThere(agentName, version.folder, formatOf(version.options)),
                    ScrapeJobFiles.missing(agentName, version.folder),
                    JsonParser.parseString(version.options).getAsJsonObject(), version.runtimeMillis / 1000,
                    ScrapeJob.routesIn(version.egress), version.askedAt.toString(),
                    iso(version.startedAt),
                    iso(version.completedAt), version.formerJobId);
        }
    }

    /** @param hasContent false when the page was not retrieved, or its file has since gone */
    public record ScrapeJobPageView(Long id, int index, String url, int depth, String servedBy, String outcome,
                                    @Nullable String reason, int chars, boolean hasContent, String fetchedAt) {

        static ScrapeJobPageView of(ScrapeJobPage page) {
            return new ScrapeJobPageView(page.id, page.pageIndex, page.url, page.crawlDepth, page.servedBy.name(),
                    page.outcome.name(), page.reason, page.chars, page.file != null, page.fetchedAt.toString());
        }
    }

    public record ScrapeJobPageContent(Long id, String url, String format, String content) {}

    /** The New scrape form's body: {@code web_scrape}'s arguments plus the agent that owns the results. */
    public record ScrapeJobStart(Long agentId, String url, @Nullable Integer maxPages, @Nullable Integer maxDepth,
                                 @Nullable Integer maxMinutes, @Nullable Boolean sameHostOnly,
                                 @Nullable Boolean respectRobots, @Nullable Boolean seedFromSitemap,
                                 @Nullable String language, @Nullable String format, @Nullable JsonObject extract,
                                 @Nullable Boolean metadata) {}

    /** What a run again takes: {@code web_scrape}'s arguments, the address in any form that counts as the scrape's. */
    public record ScrapeJobAgain(String url, @Nullable Integer maxPages, @Nullable Integer maxDepth,
                                 @Nullable Integer maxMinutes, @Nullable Boolean sameHostOnly,
                                 @Nullable Boolean respectRobots, @Nullable Boolean seedFromSitemap,
                                 @Nullable String language, @Nullable String format, @Nullable JsonObject extract,
                                 @Nullable Boolean metadata) {}

    /**
     * @param to    the place to move it to, 0 first, which makes it the latest
     * @param order the versions' numbers in the order the page shows them; another order than theirs now refuses the move
     */
    public record VersionMoveRequest(int to, List<Integer> order) {}

    /** A run whose pages and files a request opens. */
    private record Run(int number, String folder, String options) {}

    /** GET /api/scrape-jobs — the scrape last asked to run first. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ScrapeJobView.class))))
    @Operation(summary = "List background scrape jobs, the one last asked to run first, filtered by agent and state")
    @AgentAccess(value = OWN_ONLY,
            reason = "the agent filter is pinned to the caller before the query runs (JCLAW-1272)")
    public static void list(Long agentId, String state, Integer limit, Integer offset) {
        var filter = new JpqlFilter()
                .eq("agent.id", RequestPrincipal.scopedAgentId(agentId))
                .eq(STATE, parseState(state));
        long total = ScrapeJob.count(filter.toWhereClause(), filter.params());
        List<ScrapeJob> jobs = ScrapeJob.find(filter.toWhereClause() + " ORDER BY COALESCE(askedAt, createdAt) DESC, id DESC",
                        filter.params())
                .from(offset == null || offset < 0 ? 0 : offset)
                .fetch(limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT));
        response.setHeader("X-Total-Count", String.valueOf(total));
        response.setHeader("Access-Control-Expose-Headers", "X-Total-Count");
        renderJSON(GSON.toJson(ScrapeJobView.of(jobs)));
    }

    /** GET /api/scrape-jobs/{id} */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobView.class)))
    @Operation(summary = "Get one background scrape job with its counts and options")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JCLAW-1272)")
    public static void show(Long id) {
        renderJSON(GSON.toJson(ScrapeJobView.of(requireJobOrMerged(id))));
    }

    /** GET /api/scrape-jobs/{id}/pages?version=V&after=N — the pages after index N, in the order they were read. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ScrapeJobPageView.class))))
    @Operation(summary = "List the pages of a scrape's latest version, or of the version named, in the order they were read, after a cursor")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JCLAW-1272)")
    public static void pages(Long id, Integer version, Integer after, Integer limit) {
        var job = requireJobOrMerged(id);
        var run = requireRun(job, version);
        List<ScrapeJobPage> pages = ScrapeJobPage.find(
                        "job = ?1 AND runNumber = ?2 AND pageIndex > ?3 ORDER BY pageIndex",
                        job, run.number(), after == null ? 0 : after)
                .fetch(limit == null || limit <= 0 ? DEFAULT_PAGE_LIMIT : Math.min(limit, MAX_PAGE_LIMIT));
        renderJSON(GSON.toJson(pages.stream().map(ScrapeJobPageView::of).toList()));
    }

    /** GET /api/scrape-jobs/{id}/pages/{pageId}/content */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobPageContent.class)))
    @Operation(summary = "Get one scraped page's content as text")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JCLAW-1272)")
    public static void pageContent(Long id, Long pageId) {
        var job = requireJobOrMerged(id);
        ScrapeJobPage page = ScrapeJobPage.findById(pageId);
        if (page == null || !page.job.id.equals(job.id)) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Scrape job %d has no page %d.".formatted(id, pageId));
            throw ApiResponses.unreachable();
        }
        var file = page.file == null ? null : ScrapeJobFiles.existing(job.agent.name, page.file);
        if (file == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Page %d has no content: it was not retrieved, "
                    .formatted(pageId) + "or its file was deleted.");
            throw ApiResponses.unreachable();
        }
        String content;
        try {
            content = Files.readString(file);
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.IO_ERROR, "Could not read page %d: %s".formatted(pageId, e.getMessage()));
            throw ApiResponses.unreachable();
        }
        var format = formatOf(requireRun(job, page.runNumber).options());
        renderJSON(GSON.toJson(new ScrapeJobPageContent(page.id, page.url,
                format.name().toLowerCase(Locale.ROOT), content)));
    }

    /** GET /api/scrape-jobs/{id}/download?version=V — the file combining every page, as an attachment. */
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "text/plain",
            schema = @Schema(implementation = String.class)))
    @Operation(summary = "Download the file combining every page of a scrape's latest version, or of the version named")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JCLAW-1272)")
    public static void download(Long id, Integer version) {
        var job = requireJobOrMerged(id);
        var run = requireRun(job, version);
        var file = ScrapeJobFiles.existing(job.agent.name, ScrapeJobFiles.combinedFile(run.folder(), formatOf(run.options())));
        if (file == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, run.number() == job.runNumber && !job.state.terminal()
                    ? "Scrape job %d has no combined file yet; it is written when the run ends.".formatted(id)
                    : "The combined file of version %d of scrape job %d is gone.".formatted(run.number(), id));
            throw ApiResponses.unreachable();
        }
        var name = file.getFileName().toString();
        renderBinary(file.toFile(), "scrape-%d-v%d%s".formatted(job.id, run.number(), name.substring(name.indexOf('.'))));
    }

    /** POST /api/scrape-jobs — the operator's New scrape form. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobView.class)))
    @ApiResponse(responseCode = "409", description = "The agent already has a scrape of that address, which the body's scrape is")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ScrapeJobStart.class)))
    @Operation(summary = "Start a background scrape job for an agent; its limits may exceed the agent ceilings")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "an agent starts a job through web_scrape, whose limits are clamped to the ceilings")
    public static void start() {
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "The request body must be a JSON object.");
            throw ApiResponses.unreachable();
        }
        var agent = requireAgent(body);
        var submission = ScrapeJobService.submit(agent, null, requestOr400(body), false);
        ScrapeJob job = ScrapeJob.findById(submission.job().id);
        if (!submission.created() && job != null) {
            ApiResponses.error(409, ApiResponses.SCRAPE_EXISTS,
                    "This agent already has a scrape of that address: scrape job %d.".formatted(job.id),
                    SCRAPE, ScrapeJobView.of(job));
        }
        renderJSON(GSON.toJson(ScrapeJobView.of(requireJob(submission.job().id))));
    }

    /** POST /api/scrape-jobs/{id}/run — Run again, and the form when its address has a scrape. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobView.class)))
    @RequestBody(content = @Content(schema = @Schema(implementation = ScrapeJobAgain.class)))
    @Operation(summary = "Run an ended scrape again, with the options of its latest version unless the body gives others")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "an agent runs a job again through web_scrape, whose limits are clamped to the ceilings")
    public static void run(Long id) {
        var job = requireJob(id);
        var body = JsonBodyReader.readOptionalJsonBodyOr400();
        var request = body == null ? ScrapeJobService.optionsToRepeat(job) : requestOr400(body);
        if (!ScrapeAddress.same(job.url, request.url().toString())) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "url must be the scrape's own address.", FIELD, URL);
        }
        var plan = request.proxyPlan();
        var unusable = plan == null ? null : DataImpulsePlans.unusable(plan);
        if (unusable != null) {
            ApiResponses.error(409, ApiResponses.CONFLICT, "The scrape cannot run again: " + unusable + ".");
        }
        switch (ScrapeJobService.runAgain(job.id, null, request, false)) {
            case NOT_FOUND -> {
                notFound();
                throw ApiResponses.unreachable();
            }
            case NOT_ENDED -> ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Scrape job %d has not ended (%s).".formatted(id, job.state));
            case QUEUED -> renderJSON(GSON.toJson(ScrapeJobView.of(job)));
        }
    }

    private static ScrapeJobRequest requestOr400(JsonObject body) {
        try {
            return ScrapeJobRequest.forOperator(body);
        } catch (IllegalArgumentException e) {
            var message = Objects.toString(e.getMessage());
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, message, FIELD, message.split("[ :]", 2)[0]);
            throw ApiResponses.unreachable();
        }
    }

    /** POST /api/scrape-jobs/{id}/cancel */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobView.class)))
    @Operation(summary = "Stop a waiting or running scrape job; one running finishes the fetches in flight")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JCLAW-1272)")
    public static void cancel(Long id) {
        var job = requireJob(id);
        switch (ScrapeJobService.cancel(job.id)) {
            case NOT_FOUND -> {
                notFound();
                throw ApiResponses.unreachable();
            }
            case ALREADY_FINISHED -> ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Scrape job %d has already ended (%s).".formatted(id, job.state));
            // The same managed row the service changed: this request's transaction is the one it joined.
            case STOPPING, CANCELLED -> renderJSON(GSON.toJson(ScrapeJobView.of(job)));
        }
    }

    /** POST /api/scrape-jobs/{id}/pause */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobView.class)))
    @Operation(summary = "Pause a waiting or running scrape job; one running finishes the fetches in flight and keeps its place")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JCLAW-1272)")
    public static void pause(Long id) {
        var job = requireJob(id);
        switch (ScrapeJobService.pause(job.id)) {
            case NOT_FOUND -> {
                notFound();
                throw ApiResponses.unreachable();
            }
            case NOT_ACTIVE -> ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Scrape job %d is not waiting or running (%s).".formatted(id, job.state));
            case PAUSING, PAUSED -> renderJSON(GSON.toJson(ScrapeJobView.of(job)));
        }
    }

    /** POST /api/scrape-jobs/{id}/resume */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobView.class)))
    @Operation(summary = "Resume a paused or interrupted scrape job from the pages it has already read")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JCLAW-1272)")
    public static void resume(Long id) {
        var job = requireJob(id);
        switch (ScrapeJobService.resume(job.id)) {
            case NOT_FOUND -> {
                notFound();
                throw ApiResponses.unreachable();
            }
            case NOT_PAUSED -> ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Scrape job %d is not paused or interrupted (%s).".formatted(id, job.state));
            case RESUMED -> renderJSON(GSON.toJson(ScrapeJobView.of(job)));
        }
    }

    /** DELETE /api/scrape-jobs/{id} */
    @Operation(summary = "Delete a scrape job that is not waiting or running, with all its versions, their page records and their files")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JCLAW-1272)")
    public static void delete(Long id) {
        var job = requireJob(id);
        switch (ScrapeJobService.delete(job.id)) {
            case NOT_FOUND -> {
                notFound();
                throw ApiResponses.unreachable();
            }
            case NOT_FINISHED -> ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Scrape job %d is still %s; pause or stop it before deleting it.".formatted(id,
                            job.state.name().toLowerCase(Locale.ROOT)));
            case DELETED -> ApiResponses.ok();
        }
    }

    /** GET /api/scrape-jobs/{id}/versions — the latest first. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ScrapeVersionView.class))))
    @Operation(summary = "List a scrape's versions in the operator's order, the latest first")
    @AgentAccess(value = OWN_ONLY, reason = "one job the calling agent owns; main reaches every agent's (JF-1829)")
    public static void versions(Long id) {
        renderVersions(requireJobOrMerged(id));
    }

    /** POST /api/scrape-jobs/{id}/versions/{number}/move — drag-and-drop, the Move menu and the keyboard. */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = VersionMoveRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ScrapeVersionView.class))))
    @Operation(summary = "Move a version to another place; the first is the latest")
    @AgentAccess(value = OPERATOR_ONLY, reason = "which version is the latest is the operator's choice")
    public static void moveVersion(Long id, Integer number) {
        var job = requireJob(id);
        var move = JsonBodyReader.readMoveOr400("version numbers");
        ScrapeVersions.MoveResult result;
        try {
            result = ScrapeVersions.move(job.id, requireNumber(number), move.to(), move.order());
        } catch (IllegalArgumentException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, Objects.toString(e.getMessage()));
            throw ApiResponses.unreachable();
        }
        switch (result) {
            case GONE -> noVersion(id, number);
            case ORDER_CHANGED -> ApiResponses.error(409, ApiResponses.SCRAPE_VERSIONS_CHANGED,
                    "The versions are no longer in the order the move named.");
            case MOVED -> renderVersions(job);
        }
    }

    /** DELETE /api/scrape-jobs/{id}/versions/{number} */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ScrapeVersionView.class))))
    @Operation(summary = "Delete one version with its page records and its files; the only one left goes with its scrape")
    @AgentAccess(value = OPERATOR_ONLY, reason = "which versions a scrape keeps is the operator's choice")
    public static void deleteVersion(Long id, Integer number) {
        var job = requireJob(id);
        switch (ScrapeVersions.delete(job.id, requireNumber(number))) {
            case GONE -> noVersion(id, number);
            case ONLY_ONE -> ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Version %d is the only version of scrape job %d; delete the scrape instead.".formatted(number, id));
            case DELETED -> renderVersions(job);
        }
    }

    /** POST /api/scrape-jobs/{id}/index — Make searchable, and Try again. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobView.class)))
    @Operation(summary = "Index the pages of a scrape's latest version, now and whenever another version becomes the latest")
    @AgentAccess(value = OPERATOR_ONLY, reason = SEARCH_REASON)
    public static void startIndexing(Long id) {
        var job = requireJob(id);
        switch (ScrapeIndex.turnOn(job.id)) {
            case NOT_FOUND -> {
                notFound();
                throw ApiResponses.unreachable();
            }
            case NO_VERSION -> ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Scrape job %d has no version yet, so there are no pages to index.".formatted(id));
            case ON -> renderJSON(GSON.toJson(ScrapeJobView.of(job)));
        }
    }

    /** DELETE /api/scrape-jobs/{id}/index — its pages and their files stay. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeJobView.class)))
    @Operation(summary = "Take a scrape's pages out of the search index; the pages themselves stay")
    @AgentAccess(value = OPERATOR_ONLY, reason = SEARCH_REASON)
    public static void stopIndexing(Long id) {
        var job = requireJob(id);
        if (!ScrapeIndex.turnOff(job.id)) {
            notFound();
            throw ApiResponses.unreachable();
        }
        renderJSON(GSON.toJson(ScrapeJobView.of(job)));
    }

    /** GET /api/scrape-jobs/{id}/search?q=words — the pages of the latest version that hold every word. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ScrapeSearchResult.class)))
    @Operation(summary = "Search the pages of an indexed scrape's latest version, the best match first")
    @AgentAccess(value = OPERATOR_ONLY, reason = SEARCH_REASON)
    public static void search(Long id, String q, Integer limit) {
        var job = requireJob(id);
        var index = ScrapeIndex.of(job.id);
        if (index == null || index.version == null) {
            ApiResponses.error(409, ApiResponses.CONFLICT,
                    (index == null ? "Scrape job %d is not indexed." : "Scrape job %d is not indexed yet.").formatted(id));
            throw ApiResponses.unreachable();
        }
        ScrapeIndex.Found found;
        try {
            found = ScrapeIndex.search(List.of(job.id), q == null ? "" : q,
                    limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT));
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.IO_ERROR, "The search index could not be read: " + e.getMessage());
            throw ApiResponses.unreachable();
        }
        renderJSON(GSON.toJson(new ScrapeSearchResult(index.version, found.hits().stream()
                .map(hit -> new ScrapeSearchHit(hit.pageId(), hit.pageIndex(), hit.url(), hit.snippet())).toList(),
                found.filesGone(), found.more())));
    }

    private static int requireNumber(@Nullable Integer number) {
        if (number != null) return number;
        notFound();
        throw ApiResponses.unreachable();
    }

    private static void noVersion(Long id, Integer number) {
        ApiResponses.error(404, ApiResponses.NOT_FOUND, "Scrape job %d has no version %d.".formatted(id, number));
    }

    private static void renderVersions(ScrapeJob job) {
        renderJSON(GSON.toJson(ScrapeVersions.inOrder(job.id).stream()
                .map(version -> ScrapeVersionView.of(job.agent.name, version)).toList()));
    }

    private static Agent requireAgent(JsonObject body) {
        var raw = body.get(AGENT_ID);
        Agent agent = null;
        try {
            if (raw != null && !raw.isJsonNull()) agent = Agent.findById(raw.getAsLong());
        } catch (RuntimeException _) {
            agent = null;
        }
        if (agent == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "agentId must name an existing agent.",
                    FIELD, AGENT_ID);
            throw ApiResponses.unreachable();
        }
        return agent;
    }

    private static ScrapeJob.@Nullable State parseState(@Nullable String state) {
        if (state == null || state.isBlank()) return null;
        try {
            return ScrapeJob.State.valueOf(state.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Unknown state '%s'.".formatted(state),
                    FIELD, STATE);
            throw ApiResponses.unreachable();
        }
    }

    private static @Nullable String iso(@Nullable Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static ScrapeOutput.Format formatOf(String options) {
        return ScrapeJobRequest.fromJson(options).output().format();
    }

    /**
     * The run of version {@code number}, or the request ends with a 404. With no number, the latest version's, or the
     * only run there is while no run has left a version. The run going on, and one that read nothing, go by their number.
     */
    private static Run requireRun(ScrapeJob job, @Nullable Integer number) {
        var version = number == null ? ScrapeVersions.latest(job.id) : ScrapeVersions.numbered(job.id, number);
        if (version != null) return new Run(version.number, version.folder, version.options);
        if (number == null || (number == job.runNumber && ScrapeVersions.opensWithoutOne(job))) {
            return new Run(job.runNumber, job.runFolder(), job.options);
        }
        noVersion(job.id, number);
        throw ApiResponses.unreachable();
    }

    /** {@link #requireJob} for what only reads: the id of a scrape merged into another opens the one it is in now. */
    private static ScrapeJob requireJobOrMerged(Long id) {
        ScrapeJob job = id == null ? null : ScrapeJob.findById(id);
        return reachable(job == null && id != null ? ScrapeVersions.holding(id) : job, id);
    }

    /** The addressed job, or the request ends: 404 when it does not exist, 403 when another agent owns it. */
    private static ScrapeJob requireJob(Long id) {
        return reachable(id == null ? null : ScrapeJob.findById(id), id);
    }

    private static ScrapeJob reachable(@Nullable ScrapeJob job, Long id) {
        if (job == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        if (!RequestPrincipal.mayReachAgentScopedRow(job.agent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE, "Scrape job " + id + " belongs to another agent.");
        }
        return job;
    }
}
