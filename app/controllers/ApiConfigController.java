package controllers;

import com.google.gson.Gson;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.jspecify.annotations.Nullable;
import play.mvc.Controller;
import play.mvc.With;
import services.ConfigService;
import services.EventLogger;
import services.LoadTestRunner;
import services.LoggerLevelService;
import services.MainConfigWrites;
import services.PrivilegedConfig;
import utils.ApiErrorTemplates;
import utils.ApiResponses;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static controllers.AgentAccess.Level.OPEN;
import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

@With(AuthCheck.class)
public class ApiConfigController extends Controller {

    private static final Gson gson = GSON;

    /** Config key prefix reserved for the load-test harness. Users cannot save or delete these. */
    private static final String RESERVED_KEY_PREFIX =
            "provider." + LoadTestRunner.LOADTEST_PROVIDER + ".";

    /** All {@code auth.*} config is reserved: the admin password hash
     *  ({@code auth.admin.passwordHash}) and the reserved
     *  {@code auth.internal.*} keys. Auth is administered through the dedicated
     *  {@code /api/auth/*} endpoints and the Settings UI, never the generic config
     *  API -- so reserving the whole prefix closes a lockout / privilege path (e.g.
     *  an agent calling {@code DELETE /api/config/auth.admin.passwordHash} via the
     *  jclaw_api tool to wipe the password) without removing any legitimate
     *  capability. */
    private static final String AUTH_KEY_PREFIX = "auth.";

    /** Per-logger level overrides ({@code logging.level.*}) are managed solely
     *  through the dedicated {@code /api/logging/levels} endpoints and the
     *  Logging Levels section of Settings. Reserving the prefix here keeps them
     *  out of the generic config list (so they aren't double-managed) and, more
     *  importantly, off the {@code maskValue} path — a logger name containing
     *  "token"/"secret"/"key" would otherwise get its level value masked. */
    private static final String LOGGING_KEY_PREFIX = LoggerLevelService.PREFIX;

    private static final List<String> RESERVED_KEY_PREFIXES =
            List.of(RESERVED_KEY_PREFIX, AUTH_KEY_PREFIX, LOGGING_KEY_PREFIX);

    private static final String READ_CONFIG = "read the configuration";

    private static final String NOT_A_CHANGE = "The body must be a JSON object of the keys to change, each with its new "
            + "value, or null to clear it.";

    private static final String KEYS_NOT_OPEN = "PATCH /api/config cannot write %s, so nothing was saved. It writes only "
            + "%s. Every other key is the operator's to change.";

    public record ConfigEntry(String key, @Nullable String value, String updatedAt) {}

    public record ConfigListResponse(List<ConfigEntry> entries) {}

    public record ConfigSaveRequest(String key, String value) {}

    public record ConfigSaveResponse(String key, @Nullable String value, String status) {}

    public record ConfigDeleteResponse(String status, String key) {}

    /** @param notSet the keys to clear that were not set, which is how a mistyped one shows */
    public record ConfigUpdateResponse(Map<String, String> set, List<String> cleared, List<String> notSet) {}

    /** True for any key the user must not see or mutate through the
     *  Config API: the load-test reservation, every {@code auth.*} key and the
     *  {@code logging.level.*} overrides. They are not just hidden but rejected
     *  outright on save/delete, so an operator typing one by mistake gets a
     *  clear error. */
    private static boolean isReservedKey(String key) {
        return reservedPrefixOf(key).isPresent();
    }

    /** The reserved prefix {@code key} starts with. */
    private static Optional<String> reservedPrefixOf(@Nullable String key) {
        return key == null ? Optional.empty() : RESERVED_KEY_PREFIXES.stream().filter(key::startsWith).findFirst();
    }

    private static void refuseReservedKey(String key) {
        reservedPrefixOf(key).ifPresent(prefix -> ApiResponses.error(409, ApiResponses.RESERVED_KEY,
                "The config key prefix '%s' is reserved for internal use".formatted(prefix)));
    }

    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ConfigListResponse.class)))
    @Operation(summary = "List all config rows (sensitive values masked)")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the rows are the instance's setup, "
            + "every agent's settings among them")
    public static void list() {
        RequestPrincipal.requireOperatorOrMain(READ_CONFIG);
        var configs = ConfigService.listAll();
        var entries = configs.stream()
                .filter(c -> !isReservedKey(c.key()))
                .map(ApiConfigController::toView)
                .toList();
        renderJSON(gson.toJson(new ConfigListResponse(entries)));
    }

    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ConfigEntry.class)))
    @Operation(summary = "Read a config value by key")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292), as the list")
    public static void get(String key) {
        RequestPrincipal.requireOperatorOrMain(READ_CONFIG);
        if (isReservedKey(key)) notFound();
        var config = ConfigService.entry(key);
        if (config == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        renderJSON(gson.toJson(toView(config)));
    }

    /** The masked view of a row; a credential that will not decrypt reads as empty, as an unset one would. */
    private static ConfigEntry toView(ConfigService.Entry row) {
        var value = row.value();
        var shown = row.unreadable() || value == null
                ? "" : ConfigService.maskValue(row.key(), effectiveValue(row.key(), value));
        return new ConfigEntry(row.key(), shown, row.updatedAt().toString());
    }

    /**
     * The row's value once an application.conf ceiling applies, which is what takes effect. A stored
     * row can hold a looser value than the ceiling allows, and showing it would present that as live.
     */
    private static String effectiveValue(String key, String value) {
        var reconciled = PrivilegedConfig.reconcile(key, value);
        return reconciled != null ? reconciled : value;
    }


    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ConfigSaveRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ConfigSaveResponse.class)))
    @Operation(summary = "Write a config value")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "writes the instance's own security controls -- privilege escalation")
    public static void save() {

        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has("key") || !body.has("value")) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var key = body.get("key").getAsString();
        var value = body.get("value").getAsString();
        if (key.isBlank()) {
            badRequest();
        }
        refuseReservedKey(key);

        var choiceBefore = ModelChoiceLog.ofSettings(List.of(key));
        var rejection = ConfigService.setWithSideEffects(key, value);
        if (rejection != null) {
            ApiResponses.errorWithTemplate(403, ApiResponses.FORBIDDEN, rejection,
                    ApiErrorTemplates.configValueRejected());
        }
        ModelChoiceLog.settingsChanged(List.of(key), choiceBefore);

        renderJSON(gson.toJson(new ConfigSaveResponse(
                key, ConfigService.maskValue(key, ConfigService.normalized(key, value)), "ok")));
    }

    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(type = "object"),
            additionalPropertiesSchema = @Schema(type = "string", nullable = true)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ConfigUpdateResponse.class)))
    @Operation(summary = "Change or clear config keys, all or none: the body is {\"<key>\": \"<value>\"}, null clears a "
            + "key. Takes the provider and model keys of chromeBridge.find, subagent, subagent.acp, caption, "
            + "skillsPromotion and transcription.diarization, a pair together and the model on its provider's list "
            + "(subagent.acp: what the coding harness takes, the model alone for pi, gemini and opencode), and "
            + "jtokkit.safetyMultiplier.*. The operator and the main agent only")
    @AgentAccess(value = OPEN, reason = "writes only the keys services.MainConfigWrites lists, no credential, channel "
            + "or security control among them, and refuses every agent but main (JF-1002)")
    public static void update() {
        RequestPrincipal.requireOperatorOrMain("change the configuration");
        var body = JsonBodyReader.readJsonBody();
        if (body == null || body.isEmpty()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, NOT_A_CHANGE);
            throw ApiResponses.unreachable();
        }
        var choicesBefore = ModelChoiceLog.ofSettings(body.keySet());
        switch (MainConfigWrites.write(body)) {
            case MainConfigWrites.Written(var set, var cleared, var notSet) -> {
                ModelChoiceLog.settingsChanged(body.keySet(), choicesBefore);
                logChanged(set.keySet(), " set by PATCH /api/config");
                logChanged(cleared, " cleared by PATCH /api/config");
                renderJSON(gson.toJson(new ConfigUpdateResponse(set, cleared, notSet)));
            }
            case MainConfigWrites.NotOpen(var keys) -> ApiResponses.error(403, ApiResponses.OPERATOR_ONLY,
                    KEYS_NOT_OPEN.formatted(String.join(", ", keys), String.join(", ", MainConfigWrites.openKeys())));
            // 400, not save's 403: an agent must tell a value to correct from a write it may not make.
            case MainConfigWrites.Refused(var reason) -> ApiResponses.error(400, ApiResponses.INVALID_REQUEST, reason);
        }
    }

    // One line a key: jclaw_api's own line stops at 12 fields, and an event's message at EventLogger.MESSAGE_MAX_CHARS.
    // A model setting has ModelChoiceLog's line instead.
    private static void logChanged(Collection<String> keys, String what) {
        var caller = RequestPrincipal.callingAgent();
        var agent = caller == null ? null : caller.name;
        for (var key : keys) {
            if (!ModelChoiceLog.isModelSetting(key)) EventLogger.info("config", agent, null, key + what);
        }
    }

    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ConfigDeleteResponse.class)))
    @Operation(summary = "Delete a config value by key")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "deletes a config row, reverting a control to its code default -- privilege escalation")
    public static void delete(String key) {

        refuseReservedKey(key);
        var choiceBefore = ModelChoiceLog.ofSettings(List.of(key));
        ConfigService.deleteWithSideEffects(key);
        ModelChoiceLog.settingsChanged(List.of(key), choiceBefore);
        renderJSON(gson.toJson(new ConfigDeleteResponse("ok", key)));
    }

}
