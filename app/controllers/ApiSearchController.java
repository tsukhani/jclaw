package controllers;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import play.mvc.Controller;
import play.mvc.Http;
import play.mvc.With;
import services.search.LuceneIndexer;
import services.search.SearchIndexRebuild;
import services.search.SearchIndexState;
import utils.ApiResponses;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

/** The search index's rebuild after a start (JF-900): how far it has got, and what a search says while a part is short. */
@With(AuthCheck.class)
public class ApiSearchController extends Controller {

    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SearchIndexState.class)))
    @Operation(summary = "What JClaw last did to the search index and how far that rebuild has got; the search.index event "
            + "carries the same")
    @AgentAccess(value = OPERATOR_ONLY, reason = "carries the system's own error text, which can name a path on the host; "
            + "an agent's search says itself when matches can be missing")
    public static void index() {
        renderJSON(GSON.toJson(SearchIndexRebuild.state()));
    }

    /** Tells the calling agent, beside its results, when one of {@code searched} is short of its rows. */
    static void noteShortIndex(LuceneIndexer.Scope... searched) {
        var note = SearchIndexRebuild.state().agentNote(searched);
        if (note != null) Http.Response.current().setHeader(RequestPrincipal.AGENT_NOTE_HEADER, note);
    }

    /**
     * Refuses a delete by text search while one of {@code searched} still fills: the delete runs the search again, and
     * would take more rows than whoever confirmed it was shown. Refuses it too while one may hold text a row no longer has.
     */
    static void refuseDeleteFromUnsureIndex(LuceneIndexer.Scope... searched) {
        if (SearchIndexRebuild.state().stillFilling(searched)) {
            ApiResponses.error(503, ApiResponses.SEARCH_INDEX_REBUILDING, "The search index is still being rebuilt, so this "
                    + "delete could take more than the list shows. Try again when it ends.");
        }
        if (SearchIndexRebuild.mayHoldOldText(searched)) {
            ApiResponses.error(503, ApiResponses.SEARCH_FAILED, "The search index missed changes, so this delete could take "
                    + "rows that no longer match. JClaw rebuilds the index by itself; until then, select the rows to delete.");
        }
    }
}
