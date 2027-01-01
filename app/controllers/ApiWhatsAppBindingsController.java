package controllers;

import channels.WhatsAppCloudApiProbe;
import channels.WhatsAppCobaltRunner;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import models.Agent;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import play.mvc.With;
import services.EventLogger;
import services.Tx;
import utils.ApiResponses;

import java.util.Objects;
import java.util.regex.Pattern;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static controllers.AgentAccess.Level.OWN_ONLY;
import static controllers.BindingKeys.EVENT_CATEGORY_CHANNEL;
import static controllers.BindingKeys.KEY_AGENT_ID;
import static controllers.BindingKeys.KEY_ENABLED;
import static controllers.BindingKeys.KEY_TRANSPORT;
import static utils.GsonHolder.GSON;

/**
 * CRUD API for per-agent WhatsApp bindings (JCLAW-444). Mirrors
 * {@link ApiSlackBindingsController}: each binding maps one WhatsApp presence to
 * one agent, so multiple WhatsApp bots can coexist, one per agent. Replaces the
 * pre-444 app-global {@code ChannelConfig("whatsapp")}.
 *
 * <p>A binding picks a {@link WhatsAppTransport}. {@code CLOUD_API} carries the
 * Meta Graph-API credentials (phone number id + access token, plus app secret /
 * verify token for the inbound webhook). {@code WHATSAPP_WEB} carries no
 * credentials here — it's QR-paired later (JCLAW-448) — so its create form only
 * needs an agent (and surfaces the ban-risk warning in the UI).
 *
 * <p>Create and update verify Cloud-API credentials against the Graph API
 * (JCLAW-445), 422 on failure. Secrets
 * are write-only: the projection exposes presence flags, never the values.
 */
@With(AuthCheck.class)
public class ApiWhatsAppBindingsController extends ApiBindingController {

    private static final Gson gson = GSON;

    private static final String KEY_PHONE_NUMBER_ID = "phoneNumberId";
    private static final String KEY_ACCESS_TOKEN = "accessToken";
    private static final String KEY_APP_SECRET = "appSecret";
    private static final String KEY_VERIFY_TOKEN = "verifyToken";
    private static final String KEY_TEMPLATE_NAME = "templateName";
    private static final String KEY_TEMPLATE_LANGUAGE = "templateLanguage";
    private static final String KEY_DEFAULT_TARGET = "defaultTarget";
    private static final String KEY_OWNER_NUMBER = "ownerNumber";
    private static final String KEY_NEW_MESSAGE_INTERRUPTS = "newMessageInterrupts";
    public static final String MAIN_NEEDS_WHATSAPP_WEB = "The Main Agent can use WhatsApp only through WhatsApp Web: "
            + "a Cloud API binding has no owner number, so it would answer anyone who messages it.";
    private static final Pattern OWNER_NUMBER_SHAPE = Pattern.compile("^\\+?[0-9 ()\\-]+$");

    private static final String CHANNEL_WHATSAPP = "whatsapp";

    /** Flat projection the frontend consumes. The secrets ({@code accessToken},
     *  {@code appSecret}, {@code verifyToken}) are elided — only presence flags
     *  are surfaced. {@code phoneNumberId} and {@code defaultTarget} are
     *  identifiers (not secrets) so they are returned for display, like Slack's
     *  {@code teamId}. */
    private record BindingView(Long id, @Nullable Long agentId, @Nullable String agentName,
                                String transport, String phoneNumberId,
                                boolean hasAccessToken, boolean hasAppSecret,
                                boolean hasVerifyToken,
                                String verifiedName, String displayPhoneNumber,
                                String templateName, String templateLanguage,
                                String defaultTarget, String ownerNumber,
                                boolean newMessageInterrupts, boolean enabled, @Nullable String createdAt, @Nullable String updatedAt,
                                @Nullable String lastDeliveryFailureAt,
                                @Nullable Integer lastDeliveryFailureCode,
                                @Nullable String lastDeliveryFailureTitle) {
        static BindingView of(WhatsAppBinding b) {
            return new BindingView(b.id,
                    b.agent != null ? b.agent.id : null,
                    b.agent != null ? b.agent.name : null,
                    (b.transport != null ? b.transport : WhatsAppTransport.CLOUD_API).name(),
                    b.phoneNumberId,
                    b.accessToken != null && !b.accessToken.isBlank(),
                    b.appSecret != null && !b.appSecret.isBlank(),
                    b.verifyToken != null && !b.verifyToken.isBlank(),
                    b.verifiedName,
                    b.displayPhoneNumber,
                    b.templateName,
                    b.templateLanguage,
                    b.defaultTarget,
                    b.ownerNumber,
                    b.newMessageInterrupts,
                    b.enabled,
                    b.createdAt != null ? b.createdAt.toString() : null,
                    b.updatedAt != null ? b.updatedAt.toString() : null,
                    b.lastDeliveryFailureAt != null ? b.lastDeliveryFailureAt.toString() : null,
                    b.lastDeliveryFailureCode,
                    b.lastDeliveryFailureTitle);
        }
    }

    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = BindingView.class))))
    @AgentAccess(value = OWN_ONLY, reason = "pinned to the caller's own bindings; main lists every agent's (JF-285)")
    public static void list() {
        var scoped = RequestPrincipal.scopedAgentId(null);
        var items = WhatsAppBinding.<WhatsAppBinding>findAll().stream()
                .filter(b -> scoped == null || (b.agent != null && scoped.equals(b.agent.id)))
                .map(BindingView::of)
                .toList();
        renderJSON(gson.toJson(items));
    }


    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = BindingView.class)))
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = WhatsAppBinding.class)))
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "binds a WhatsApp presence to an agent and stores its Cloud API credentials")
    public static void create() {

        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        var transport = BindingKeys.parseTransport(body, WhatsAppTransport.CLOUD_API, WhatsAppTransport::parse);
        Long agentId = body.has(KEY_AGENT_ID) && !body.get(KEY_AGENT_ID).isJsonNull()
                ? body.get(KEY_AGENT_ID).getAsLong() : null;
        if (agentId == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "agentId is required");
            throw ApiResponses.unreachable();
        }

        String phoneNumberId = readOptionalString(body, KEY_PHONE_NUMBER_ID);
        String accessToken = readOptionalString(body, KEY_ACCESS_TOKEN);
        String ownerNumber = readOwnerNumber(body);
        requireCloudApiCredentials(transport, phoneNumberId, accessToken);

        Agent agent = requireEnabledAgent(agentId);
        refuseCloudApiOnMain(agent, transport);
        if (phoneNumberId != null && WhatsAppBinding.findByPhoneNumberId(phoneNumberId) != null) {
            ApiResponses.error(409, ApiResponses.PHONE_NUMBER_CONFLICT, "A binding with this phone number id already exists");
        }
        // JCLAW-723: 1:1 agent<->binding privacy invariant — a second binding on
        // one agent would share its memory across WhatsApp numbers/owners.
        rejectAgentAlreadyBound(agent, WhatsAppBinding::findByAgent, "WhatsApp", ApiResponses.AGENT_ALREADY_BOUND);

        var binding = new WhatsAppBinding();
        binding.transport = transport;
        binding.agent = agent;
        binding.phoneNumberId = phoneNumberId;
        binding.accessToken = accessToken;
        binding.appSecret = readOptionalString(body, KEY_APP_SECRET);
        binding.verifyToken = readOptionalString(body, KEY_VERIFY_TOKEN);
        binding.templateName = readOptionalString(body, KEY_TEMPLATE_NAME);
        binding.templateLanguage = readOptionalString(body, KEY_TEMPLATE_LANGUAGE);
        // JCLAW-425: Cloud-API proactive-send recipient. An identifier, not a secret.
        binding.defaultTarget = readOptionalString(body, KEY_DEFAULT_TARGET);
        binding.ownerNumber = ownerNumber;
        binding.newMessageInterrupts = Boolean.TRUE.equals(
                JsonBodyReader.optBooleanOr400(body, KEY_NEW_MESSAGE_INTERRUPTS));
        binding.enabled = !Boolean.FALSE.equals(JsonBodyReader.optBooleanOr400(body, KEY_ENABLED));

        // JCLAW-445: verify the Cloud-API credentials against the Graph API BEFORE
        // persisting. A bad token / unverified number is rejected with 422 so the
        // operator never saves a binding that can't deliver. WHATSAPP_WEB has no
        // Cloud-API credentials to probe — it's skipped (the helper returns early).
        if (!verifyCloudApiCredentials(binding, transport, phoneNumberId, accessToken)) {
            return; // 422 already sent by the helper
        }
        binding.save();

        EventLogger.info(EVENT_CATEGORY_CHANNEL, agent.name, CHANNEL_WHATSAPP,
                "Binding %d created".formatted(binding.id));
        // JCLAW-449: open the WhatsApp-Web (Cobalt) connection now if this binding
        // uses that transport, rather than waiting for the next app boot. No-op for
        // Cloud-API bindings (reconcile only touches the WHATSAPP_WEB set).
        WhatsAppCobaltRunner.reconcile();
        renderJSON(gson.toJson(BindingView.of(binding)));
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = BindingView.class)))
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = WhatsAppBinding.class)))
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "repoints a WhatsApp presence at another agent and rewrites its credentials")
    public static void update(Long id) {

        var binding = WhatsAppBinding.<WhatsAppBinding>findById(id);
        if (binding == null) notFound();

        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        // Capture the credential identity before mutation so we only re-probe when
        // the transport, phoneNumberId or accessToken actually changes (JCLAW-445) — an
        // unrelated edit (enable/disable, verifyToken) must not pay a Graph round-trip,
        // but a switch back to the Cloud API checks stored credentials since revoked.
        WhatsAppTransport prevTransport = binding.transport;
        String prevPhoneNumberId = binding.phoneNumberId;
        String prevAccessToken = binding.accessToken;
        String ownerNumber = readOwnerNumber(body);

        applyPhoneNumberIdUpdate(binding, body);
        applyAgentUpdate(binding, body, WhatsAppBinding::findByAgent, "WhatsApp", ApiResponses.AGENT_ALREADY_BOUND);
        applyOptionalFieldUpdates(binding, body);
        if (body.has(KEY_OWNER_NUMBER)) binding.ownerNumber = ownerNumber;
        refuseCloudApiOnMain(binding.agent, binding.transport);
        // Only a switch: a binding already on the Cloud API may still clear its phone number id.
        if (prevTransport != WhatsAppTransport.CLOUD_API) {
            requireCloudApiCredentials(binding.transport, binding.phoneNumberId, binding.accessToken);
        }

        boolean reprobe = prevTransport != binding.transport
                || !Objects.equals(prevPhoneNumberId, binding.phoneNumberId)
                || !Objects.equals(prevAccessToken, binding.accessToken);
        if (reprobe
                && !verifyCloudApiCredentials(binding, binding.transport,
                        binding.phoneNumberId, binding.accessToken)) {
            return; // 422 already sent by the helper
        }
        binding.save();

        EventLogger.info(EVENT_CATEGORY_CHANNEL,
                binding.agent != null ? binding.agent.name : null, CHANNEL_WHATSAPP,
                "Binding %d updated".formatted(binding.id));
        // JCLAW-449: reconcile so a transport/enabled change starts or stops the
        // WhatsApp-Web connection immediately.
        WhatsAppCobaltRunner.reconcile();
        renderJSON(gson.toJson(BindingView.of(binding)));
    }

    /** Whether {@link #pair} started a new pairing attempt. */
    private record PairView(boolean started) {}

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = PairView.class)))
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "opens a WhatsApp-Web connection whose code links whoever scans it to the binding")
    public static void pair(Long id) {
        var binding = WhatsAppBinding.<WhatsAppBinding>findById(id);
        if (binding == null) notFound();
        renderJSON(gson.toJson(new PairView(WhatsAppCobaltRunner.pairAgain(binding))));
    }

    @SuppressWarnings("java:S2259")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "removing a binding silently takes the operator's WhatsApp channel offline")
    public static void delete(Long id) {

        var binding = WhatsAppBinding.<WhatsAppBinding>findById(id);
        if (binding == null) notFound();
        String agentName = binding.agent != null ? binding.agent.name : null;
        binding.delete();
        EventLogger.info(EVENT_CATEGORY_CHANNEL, agentName, CHANNEL_WHATSAPP,
                "Binding %d deleted".formatted(id));
        // JCLAW-449: close the WhatsApp-Web connection if the deleted binding had one, and remove its session folder;
        // after the commit, so the close's wait holds no row lock and a rolled-back delete keeps both.
        Tx.afterCommit(() -> WhatsAppCobaltRunner.deleted(id));
        ApiResponses.ok();
    }

    // ── credential verification (JCLAW-445) ──

    /**
     * Sends a 400 and throws when the transport is CLOUD_API and either the phone
     * number id (the outbound sender) or the access token is null. appSecret and
     * verifyToken are required for inbound but may be filled in later
     * (save-then-complete, mirroring Slack).
     */
    private static void requireCloudApiCredentials(WhatsAppTransport transport,
                                                   @Nullable String phoneNumberId,
                                                   @Nullable String accessToken) {
        if (transport == WhatsAppTransport.CLOUD_API
                && (phoneNumberId == null || accessToken == null)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "The Cloud API transport requires a phone number id and an access token");
            throw ApiResponses.unreachable();
        }
    }

    /**
     * Probe the Cloud-API credentials and cache the resolved identity onto the
     * binding, or send a 422 and return {@code false} on failure. A no-op (returns
     * {@code true}) for WHATSAPP_WEB or when either credential is absent — a
     * CLOUD_API create, and an update switching to CLOUD_API, already require both
     * via {@link #requireCloudApiCredentials}, so the only absent-credential path here
     * is an update to a binding already on CLOUD_API that lacks the phone number id,
     * which we let through unverified (and leaves the cached identity untouched).
     *
     * <p>On success the binding's {@code verifiedName}/{@code displayPhoneNumber}
     * are populated from the probe so the projection can surface them; on failure
     * the caller must NOT save (the 422 short-circuits the request).
     */
    @SuppressWarnings("java:S2259")
    private static boolean verifyCloudApiCredentials(WhatsAppBinding binding,
                                                     WhatsAppTransport transport,
                                                     @Nullable String phoneNumberId,
                                                     @Nullable String accessToken) {
        if (transport != WhatsAppTransport.CLOUD_API
                || phoneNumberId == null || accessToken == null) {
            return true;
        }
        return switch (WhatsAppCloudApiProbe.probe(phoneNumberId, accessToken)) {
            case WhatsAppCloudApiProbe.Verified(String name, String number) -> {
                binding.verifiedName = name;
                binding.displayPhoneNumber = number;
                yield true;
            }
            case WhatsAppCloudApiProbe.Failed(String reason) -> {
                EventLogger.warn(EVENT_CATEGORY_CHANNEL,
                        binding.agent != null ? binding.agent.name : null, CHANNEL_WHATSAPP,
                        "Cloud-API credential verification failed: " + reason);
                ApiResponses.error(422, ApiResponses.CLOUD_API_VERIFICATION_FAILED,
                        "WhatsApp Cloud-API verification failed: " + reason);
                yield false;
            }
        };
    }

    // ── update helpers ──

    /** The WhatsApp-Web DM owner normalized to {@code +<digits>}, null when absent or blank; 400 when not E.164. */
    private static @Nullable String readOwnerNumber(JsonObject body) {
        String raw = readOptionalString(body, KEY_OWNER_NUMBER);
        if (raw == null) return null;
        var digits = raw.replaceAll("\\D", "");
        // A leading 0 is a trunk or international prefix, never a country code, so it can never match a sender.
        if (!OWNER_NUMBER_SHAPE.matcher(raw).matches() || digits.length() < 7 || digits.length() > 15
                || digits.startsWith("0")) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "ownerNumber must be an E.164 phone number, e.g. +15551234567");
        }
        return "+" + digits;
    }

    /** phoneNumberId is an identifier (not a secret): always editable, with the
     *  same cross-binding uniqueness guard as create. */
    @SuppressWarnings("java:S2259")
    private static void applyPhoneNumberIdUpdate(WhatsAppBinding binding, JsonObject body) {
        if (!body.has(KEY_PHONE_NUMBER_ID)) return;
        String next = readOptionalString(body, KEY_PHONE_NUMBER_ID);
        if (Objects.equals(next, binding.phoneNumberId)) return;
        if (next != null) {
            var existing = WhatsAppBinding.findByPhoneNumberId(next);
            if (existing != null && !existing.id.equals(binding.id)) {
                ApiResponses.error(409, ApiResponses.PHONE_NUMBER_CONFLICT, "A binding with this phone number id already exists");
            }
        }
        binding.phoneNumberId = next;
    }

    /** The Main Agent answers only its owner, and a Cloud-API binding has no owner number to check (JF-1070). */
    private static void refuseCloudApiOnMain(@Nullable Agent agent, @Nullable WhatsAppTransport transport) {
        if (agent != null && agent.isMain() && transport == WhatsAppTransport.CLOUD_API) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, MAIN_NEEDS_WHATSAPP_WEB);
            throw ApiResponses.unreachable();
        }
    }

    private static void applyOptionalFieldUpdates(WhatsAppBinding binding, JsonObject body) {
        if (body.has(KEY_TRANSPORT)) binding.transport = BindingKeys.parseTransport(body, binding.transport, WhatsAppTransport::parse);
        // Secrets: a present-and-non-blank value replaces; a blank leaves the
        // stored value untouched (the form sends blank to keep existing).
        if (body.has(KEY_ACCESS_TOKEN)) {
            String v = readOptionalString(body, KEY_ACCESS_TOKEN);
            if (v != null) binding.accessToken = v;
        }
        if (body.has(KEY_APP_SECRET)) {
            String v = readOptionalString(body, KEY_APP_SECRET);
            if (v != null) binding.appSecret = v;
        }
        if (body.has(KEY_VERIFY_TOKEN)) {
            String v = readOptionalString(body, KEY_VERIFY_TOKEN);
            if (v != null) binding.verifyToken = v;
        }
        // Template name/lang are plain config, not secrets: a present key replaces
        // (including clearing to null, since blank → "no template configured").
        if (body.has(KEY_TEMPLATE_NAME)) {
            binding.templateName = readOptionalString(body, KEY_TEMPLATE_NAME);
        }
        if (body.has(KEY_TEMPLATE_LANGUAGE)) {
            binding.templateLanguage = readOptionalString(body, KEY_TEMPLATE_LANGUAGE);
        }
        // JCLAW-425: default recipient is plain config (not a secret) — a present
        // key replaces, including clearing to null (blank → "no recipient set").
        if (body.has(KEY_DEFAULT_TARGET)) {
            binding.defaultTarget = readOptionalString(body, KEY_DEFAULT_TARGET);
        }
        var interrupts = JsonBodyReader.optBooleanOr400(body, KEY_NEW_MESSAGE_INTERRUPTS);
        if (interrupts != null) binding.newMessageInterrupts = interrupts;
        var enabled = JsonBodyReader.optBooleanOr400(body, KEY_ENABLED);
        if (enabled != null) binding.enabled = enabled;
    }

}
