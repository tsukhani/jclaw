package controllers;

import channels.WhatsAppCobaltRunner;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import play.mvc.Controller;
import play.mvc.With;
import services.BindingService;
import utils.ApiResponses;

import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Read-only QR-pairing status endpoint for WhatsApp-Web (Cobalt) bindings
 * (JCLAW-448). Its own controller, separate from
 * {@link ApiWhatsAppBindingsController} (which the Cloud-API track owns), so the
 * two tracks never touch the same file.
 *
 * <p>The {@link channels.WhatsAppCobaltRunner} populates a process-global map of
 * pending QR strings as Cobalt emits them during pairing; this endpoint surfaces
 * the latest one plus a paired/unpaired flag so the pairing UI can poll
 * (render the QR, then flip to "connected" once the user scans it). It never
 * mutates session state — pairing is driven entirely by the runner.
 */
@With(AuthCheck.class)
public class WhatsAppQrController extends Controller {

    /** JSON shape the pairing UI polls. {@code qr} is the latest pending QR
     *  string (null once paired or before the first QR is emitted); {@code paired}
     *  is true once the session is connected with an owner JID; {@code problem} says why pairing stopped with no code,
     *  null while it has not. */
    private record QrStatus(Long bindingId, String transport, boolean paired, @Nullable String qr,
                            @Nullable String problem) {}

    /**
     * GET the pairing status for one binding. 404 when the binding doesn't exist;
     * a {@code paired:false, qr:null} response for a Cloud-API binding (which never
     * pairs via QR) so the UI can distinguish "wrong transport" cheaply.
     */
    @AgentAccess(value = OWN_ONLY, reason = "a binding of another agent is refused with agent_scope (JF-285)")
    public static void status(Long id) {
        WhatsAppBinding binding = BindingService.findWhatsAppBindingById(id);
        notFoundIfNull(binding);
        // A pairing QR links whoever scans it to the binding's WhatsApp account (JF-285).
        if (!RequestPrincipal.mayReachAgentScopedRow(binding.agent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE, "WhatsApp binding " + id + " belongs to another agent.");
        }

        boolean isWeb = binding.transport == WhatsAppTransport.WHATSAPP_WEB;
        boolean paired = isWeb && WhatsAppCobaltRunner.isPaired(id);
        // Suppress the QR once paired — a stale QR after pairing would be confusing.
        String qr = isWeb && !paired ? WhatsAppCobaltRunner.pendingQr(id) : null;
        String problem = isWeb && !paired ? WhatsAppCobaltRunner.pairingProblem(id) : null;

        var status = new QrStatus(
                binding.id,
                (binding.transport != null ? binding.transport : WhatsAppTransport.CLOUD_API).name(),
                paired,
                qr,
                problem);
        renderJSON(GSON.toJson(status));
    }
}
