package controllers;

import com.google.gson.Gson;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import play.mvc.Controller;
import play.mvc.With;
import services.EventLogQuery;
import utils.ApiResponses;

import java.time.Instant;
import java.util.List;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

@With(AuthCheck.class)
public class ApiLogsController extends Controller {

    private static final Gson gson = GSON;

    public record LogEntry(Long id, String timestamp, String level, String category,
                           String agentId, String channel, String message, String details) {}

    public record LogListResponse(List<LogEntry> events, int limit, int offset) {}

    // S107: nine @QueryParam args is the Play 1.x action-method convention —
    // each maps 1:1 to a request query parameter the operator may set
    // independently. Bundling into a DTO would force callers (and OpenAPI
    // generation) to flatten on the wire anyway.
    @SuppressWarnings("java:S107")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = LogListResponse.class)))
    @AgentAccess(OPERATOR_ONLY)
    public static void list(String category, String level, String agentId, String channel,
                            String since, String until, String search,
                            Integer limit, Integer offset) {
        int effectiveLimit = (limit != null && limit > 0) ? Math.min(limit, 500) : 100;
        int effectiveOffset = (offset != null && offset >= 0) ? offset : 0;

        var filter = new EventLogQuery.Filter(category, level, agentId, channel,
                parseInstantFilter("since", since), parseInstantFilter("until", until), search);
        var events = EventLogQuery.page(filter, effectiveLimit, effectiveOffset);

        var entries = events.stream().map(e -> new LogEntry(
                e.id,
                e.timestamp.toString(),
                e.level,
                e.category,
                e.agentId,
                e.channel,
                e.message,
                e.details
        )).toList();

        renderJSON(gson.toJson(new LogListResponse(entries, effectiveLimit, effectiveOffset)));
    }

    /** The distinct categories present in the event log, in code-point order. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = String.class))))
    @AgentAccess(OPERATOR_ONLY)
    public static void categories() {
        var categories = JPA.em()
                .createQuery("SELECT DISTINCT e.category FROM EventLog e", String.class)
                .getResultList().stream().sorted().toList();
        renderJSON(gson.toJson(categories));
    }

    /**
     * Parse an ISO-8601 {@code since}/{@code until} filter bound. Blank or absent
     * yields {@code null} (no bound). An unparseable value renders a 400 rather
     * than letting {@link Instant#parse}'s {@code DateTimeParseException} bubble
     * out as a 500 — mirroring {@code ApiSubagentRunsController.parseSinceFilter}.
     */
    private static @Nullable Instant parseInstantFilter(String name, String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Instant.parse(value);
        } catch (Exception _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Invalid '" + name + "' value '" + value + "' — expected ISO-8601 instant.");
            throw ApiResponses.unreachable();
        }
    }
}
