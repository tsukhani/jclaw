package controllers;

import org.jspecify.annotations.Nullable;
import play.db.jpa.NoTransaction;
import play.mvc.Controller;
import services.WireGuardAccess;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;

/**
 * The far end of the WireGuard card's reachability check (JF-800). It sits under {@code /api/webhooks/} so a proxy that
 * forwards only the webhook paths passes it too. It answers 200 with the nonce only while this JVM's check holds it
 * pending, once, and 404 to anything else, so an unauthenticated caller learns nothing from it.
 */
public class WebhookReachabilityController extends Controller {

    private static final String GATE_PREFIX = "reachability.webhook";

    @AgentAccess(OPERATOR_ONLY)
    @NoTransaction
    public static void reachability(@Nullable String nonce) {
        var clientIp = WebhookIngressGate.resolveClientIp(GATE_PREFIX);
        // Its own bucket: WhatsApp keys its limiter on the same address, often the proxy's.
        WebhookIngressGate.enforcePreAuth("wireguard", "reachability:" + clientIp, GATE_PREFIX, clientIp);
        if (nonce != null && WireGuardAccess.consumeNonce(nonce)) {
            renderText(nonce);
        } else {
            response.status = 404;
            renderText("Not Found");
        }
    }
}
