package controllers;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.jspecify.annotations.Nullable;
import play.db.jpa.NoTransaction;
import play.mvc.Controller;
import play.mvc.With;
import services.ConfigService;
import services.EventLogger;
import services.TailscaleFunnel;
import services.WireGuardAccess;
import utils.ApiResponses;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

/**
 * The WireGuard card's API (JF-800): the public base URL of a reverse proxy on a WireGuard peer, the switch that makes
 * it this instance's public address in place of Tailscale Funnel, and whether a request sent there comes back.
 */
@With(AuthCheck.class)
public class ApiWireGuardController extends Controller {

    private static final String CATEGORY = "wireguard";
    private static final String FIELD_ENABLED = "enabled";
    private static final String FIELD_URL = "publicBaseUrl";

    /**
     * @param installed false when JClaw looked and found no WireGuard on this computer
     * @param state     {@code off}, {@code unchecked}, {@code answering} or {@code not_answering}
     * @param reason    why the address does not answer, or null
     * @param checkedAt when the address was last checked, or null
     * @param since     when the address began answering or stopped, or null
     */
    public record StatusResponse(boolean enabled, @Nullable String publicBaseUrl, boolean installed, String state,
                                 @Nullable String reason, @Nullable String checkedAt, @Nullable String since) {}

    /** GET /api/wireguard — the switch, the base URL and the last check of it. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Read the WireGuard public address and whether it answers")
    @AgentAccess(OPERATOR_ONLY)
    public static void status() {
        renderJSON(GSON.toJson(view()));
    }

    /**
     * POST /api/wireguard — body {@code {"enabled":bool,"publicBaseUrl":string?}}. Turning it on switches Tailscale
     * Funnel off as Funnel's own switch does, stores the URL and checks it before answering. Outside a transaction,
     * since the check waits on the network.
     */
    @SuppressWarnings("java:S2259")
    @AgentAccess(value = OPERATOR_ONLY, reason = "sets the public address in front of this instance")
    @NoTransaction
    public static void toggle() {
        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has(FIELD_ENABLED) || !body.get(FIELD_ENABLED).isJsonPrimitive()) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        boolean enabled = body.get(FIELD_ENABLED).getAsBoolean();
        var url = JsonBodyReader.optString(body, FIELD_URL, true);
        if (url != null) {
            var rejection = ConfigService.rejectionFor(WireGuardAccess.CFG_PUBLIC_BASE_URL, url);
            if (rejection != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, rejection);
        }

        if (enabled) {
            switchOn(url);
        } else {
            if (url != null) ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, url);
            WireGuardAccess.switchOff();
        }
        renderJSON(GSON.toJson(view()));
    }

    private static void switchOn(@Nullable String url) {
        if (url == null && WireGuardAccess.publicBaseUrl() == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Enter the public base URL of the proxy on your WireGuard peer before you turn WireGuard on.");
        }
        if (TailscaleFunnel.isFunnelEnabled() || TailscaleFunnel.funnelStartedHere()) {
            TailscaleFunnel.switchOff();
        }
        if (url != null) ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, url);
        var refused = ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true");
        if (refused != null) ApiResponses.error(409, ApiResponses.CONFLICT, refused);
        EventLogger.info(CATEGORY, "WireGuard enabled via API");
        WireGuardAccess.checkNow();
    }

    private static StatusResponse view() {
        boolean enabled = WireGuardAccess.isEnabled();
        var url = WireGuardAccess.publicBaseUrl();
        boolean installed = WireGuardAccess.installed();
        if (!enabled) return new StatusResponse(false, url, installed, "off", null, null, null);
        var check = WireGuardAccess.lastCheck();
        if (check == null) return new StatusResponse(true, url, installed, "unchecked", null, null, null);
        return new StatusResponse(true, url, installed,
                check.state() == WireGuardAccess.State.ANSWERING ? "answering" : "not_answering",
                check.reason(), check.checkedAt().toString(), check.since().toString());
    }
}
