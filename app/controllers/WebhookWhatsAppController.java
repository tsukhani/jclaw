package controllers;

import channels.InboundEventDedup;
import channels.WhatsAppChannel;
import channels.WhatsAppCloudApiParser;
import channels.WhatsAppDeliveryStatus;
import channels.WhatsAppInbound;
import channels.WhatsAppInboundMessage;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.WhatsAppAcceptedMessage;
import models.WhatsAppBinding;
import models.WhatsAppConversationWindow;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import play.db.jpa.NoTransaction;
import play.mvc.Controller;
import play.mvc.Http;
import services.EventLogger;
import services.Tx;
import utils.AppClock;
import utils.WebhookUtil;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;


/**
 * Cloud-API inbound webhook for WhatsApp (JCLAW-446). Per-binding routed: a single
 * endpoint serves every Cloud-API {@link WhatsAppBinding} on the instance, routing
 * each message to its binding by its {@code phone_number_id} (POST) or each request
 * by the {@code verify_token} (GET hub-verification). Mirrors the per-binding shape
 * of {@link WebhookSlackController}/{@link WebhookTelegramController}.
 *
 * <p>The controller does no business logic: it verifies the request (HMAC for POST,
 * token match for GET), parses via {@link WhatsAppCloudApiParser}, records the 24h
 * customer-service window (JCLAW-447), and hands each normalized message to
 * {@link WhatsAppInbound#dispatchMessage} — the single inbound seam that owns
 * dedup, the access gate, media staging, and agent dispatch. It returns {@code ok()}
 * immediately (fast-ack) so Meta doesn't retry; dispatch runs off-thread inside the
 * seam.
 */
public class WebhookWhatsAppController extends Controller {

    private static final String CHANNEL_WHATSAPP = "whatsapp";
    private static final String CATEGORY_CHANNEL = "channel";
    /** JCLAW-783: config prefix for this channel's ingress-gate limits (mirrors telegram.webhook.*). */
    private static final String CFG_PREFIX = "whatsapp.webhook";
    /** An unsigned body reaches the search for its signed owner, so it costs at most this many lookups and HMACs. */
    private static final int MAX_ROUTED_NUMBERS = 20;

    /**
     * GET — Meta hub-verification challenge. Resolves the binding whose
     * {@code verifyToken} matches {@code hub.verify_token} and echoes
     * {@code hub.challenge}; 403 when no enabled binding owns the token (or the
     * mode isn't {@code subscribe}).
     */
    @AgentAccess(OPERATOR_ONLY)
    public static void verify(String hubMode, String hubVerifyToken, String hubChallenge) {
        // Play maps hub.mode → hubMode etc. via query params; fall back to the
        // dotted names that Play can't bind to a Java identifier.
        var mode = firstNonNull(params.get("hub.mode"), hubMode);
        var verifyToken = firstNonNull(params.get("hub.verify_token"), hubVerifyToken);
        var challenge = firstNonNull(params.get("hub.challenge"), hubChallenge);

        var binding = WhatsAppBinding.findByVerifyToken(verifyToken);
        if (!"subscribe".equals(mode) || binding == null) {
            EventLogger.warn(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP, "Webhook verification failed");
            forbidden();
        }

        EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP, "Webhook verified");
        renderText(challenge);
    }

    /**
     * POST — inbound message notifications. The body counts once the {@code appSecret} of a
     * binding whose {@code phone_number_id} it names verifies its {@code X-Hub-Signature-256}
     * HMAC (a binding with no secret verifies none, JCLAW-16). Each message is then windowed and
     * dispatched, and each failed status recorded, under the binding that owns its number,
     * provided that binding's secret also verifies the signature; then the request is fast-acked.
     * Runs outside a request transaction, so each message's id claim commits on its own (JCLAW-1520).
     */
    @SuppressWarnings("java:S2259")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "inbound provider callback, authenticated by Meta's X-Hub-Signature-256")
    @NoTransaction
    public static void webhook() {
        // JCLAW-783: pre-auth ingress gate, keyed on the source IP (the routing id
        // is only in the parsed body, so it can't key the limiter pre-parse).
        // Rate-limit + Content-Length cap run BEFORE readRawBody /
        // JsonParser.parseString / findByPhoneNumberId, so a flood or oversized POST
        // is rejected (429 / 413) before spending any of that work.
        var clientIp = WebhookIngressGate.resolveClientIp(CFG_PREFIX);
        long maxBodyBytes = WebhookIngressGate.enforcePreAuth(CHANNEL_WHATSAPP, clientIp, CFG_PREFIX, clientIp);

        String rawBody;
        try {
            rawBody = WebhookUtil.readRawBody();
        } catch (Exception _) {
            EventLogger.error(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP, "Failed to read request body");
            error();
            return; // javac definite-assignment: rawBody is unassigned on this catch path
        }
        // JCLAW-783: read-length backstop for a chunked / lying Content-Length.
        WebhookIngressGate.enforceReadLength(CHANNEL_WHATSAPP, clientIp, CFG_PREFIX, clientIp, rawBody, maxBodyBytes);

        JsonObject payload;
        try {
            payload = JsonParser.parseString(rawBody).getAsJsonObject();
        } catch (Exception _) {
            // Malformed JSON — ack so Meta doesn't retry a body we can't parse.
            ok();
            return;
        }

        var numbers = WhatsAppCloudApiParser.phoneNumberIds(payload);
        var signatureHeader = Http.Request.current().headers.get("x-hub-signature-256");
        var owners = new SignedOwners(rawBody, signatureHeader == null ? null : signatureHeader.value());
        var binding = owners.firstOf(numbers);
        if (binding == null) {
            refuse(numbers.isEmpty() ? null : numbers.getFirst());
            return;
        }

        recordFailedStatuses(owners, binding, payload);

        var now = AppClock.now();
        var accepted = new ArrayList<Accepted>();
        for (var received : WhatsAppCloudApiParser.parse(payload)) {
            var msg = received.message();
            var number = msg.phoneNumberId();
            var target = owners.of(number);
            if (target == null) {
                // Meta posts all of an app's numbers here; only a binding whose secret signed the body may take one.
                EventLogger.warn(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                        "WhatsApp message %s for phone number %s skipped in a webhook for binding %d"
                                .formatted(msg.messageId(), number, binding.id));
                continue;
            }
            if (Boolean.TRUE.equals(Tx.run(() -> WhatsAppAcceptedMessage.isRecorded(msg.messageId())))) {
                EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                        "Duplicate WhatsApp event %s dropped".formatted(msg.messageId()));
                continue;
            }
            // JCLAW-784 (VULN-012): the HMAC covers only the body, so an unseen id is accepted only within
            // Meta's redelivery window. A legitimate message always carries a timestamp; a missing one fails closed.
            var sentAt = received.sentAt();
            if (sentAt == null || !WhatsAppChannel.isFreshTimestamp(sentAt, now)) {
                EventLogger.warn(EventLogger.WEBHOOK_SIGNATURE_FAILURE, null, CHANNEL_WHATSAPP,
                        "Webhook rejected: stale/replayed timestamp for binding " + target.id);
                unauthorized("Stale request");
                return;
            }
            var ageSeconds = now.getEpochSecond() - sentAt.getEpochSecond();
            if (ageSeconds > WhatsAppChannel.DELAYED_AFTER_SECONDS) {
                EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                        "Delayed WhatsApp message %s accepted %d s after it was sent"
                                .formatted(msg.messageId(), ageSeconds));
            }
            // Meta's 24h window runs from the customer's send, so a late redelivery must not reopen it at receipt.
            accepted.add(new Accepted(target, msg, sentAt.isAfter(now) ? now : sentAt));
        }

        for (var a : accepted) {
            // JCLAW-447: reactions still open the 24h window — the user touched the conversation.
            Tx.run(() -> WhatsAppConversationWindow.recordInbound(a.binding().id, a.message().from(), a.sentAt()));
            WhatsAppInbound.dispatchMessage(a.binding(), a.message());
        }
        ok();
    }

    private record Accepted(WhatsAppBinding binding, WhatsAppInboundMessage message, Instant sentAt) {}

    /** The bindings one body counts for: each owns a number it names, and has the app secret that signed it. */
    private static final class SignedOwners {

        private final String rawBody;
        private final @Nullable String signature;
        private final Map<String, Optional<WhatsAppBinding>> byNumber = new HashMap<>();

        SignedOwners(String rawBody, @Nullable String signature) {
            this.rawBody = rawBody;
            this.signature = signature;
        }

        /** The first of {@code numbers} with a signed owner, looked for among {@link #MAX_ROUTED_NUMBERS} distinct ones. */
        @Nullable WhatsAppBinding firstOf(List<@Nullable String> numbers) {
            return numbers.stream().filter(Objects::nonNull).distinct().limit(MAX_ROUTED_NUMBERS)
                    .map(this::of).filter(Objects::nonNull).findFirst().orElse(null);
        }

        /** The enabled Cloud-API binding for {@code phoneNumberId} whose app secret signed the body, else null. */
        @Nullable WhatsAppBinding of(@Nullable String phoneNumberId) {
            if (phoneNumberId == null || signature == null) return null;
            return byNumber.computeIfAbsent(phoneNumberId, n -> Optional.ofNullable(cloudBinding(n))
                    .filter(b -> hasAppSecret(b) && WhatsAppChannel.verifySignature(b.appSecret, rawBody, signature)))
                    .orElse(null);
        }
    }

    private static @Nullable WhatsAppBinding cloudBinding(@Nullable String phoneNumberId) {
        var b = Tx.run(() -> WhatsAppBinding.findByPhoneNumberId(phoneNumberId));
        return b != null && b.enabled && b.transport == WhatsAppTransport.CLOUD_API ? b : null;
    }

    private static boolean hasAppSecret(WhatsAppBinding binding) {
        return binding.appSecret != null && !binding.appSecret.isBlank();
    }

    /**
     * Answers a body no binding signed for, by the number of its first value alone: an answer that turned on a later
     * number would let one unsigned request test many numbers for a binding.
     */
    private static void refuse(@Nullable String phoneNumberId) {
        var binding = cloudBinding(phoneNumberId);
        if (binding == null) {
            // Unknown / disabled / non-Cloud-API target: ack (no retry) but do nothing.
            ok();
            return;
        }
        EventLogger.warn(EventLogger.WEBHOOK_SIGNATURE_FAILURE, null, CHANNEL_WHATSAPP,
                (hasAppSecret(binding) ? "Invalid webhook signature for binding "
                        : "Webhook rejected: appSecret not configured for binding ") + binding.id);
        unauthorized("Invalid signature");
    }

    private static void recordFailedStatuses(SignedOwners owners, WhatsAppBinding routed, JsonObject payload) {
        for (var received : WhatsAppCloudApiParser.parseStatuses(payload)) {
            var status = received.status();
            if (!status.failed()) continue;
            var owner = owners.of(received.phoneNumberId());
            if (owner == null) {
                EventLogger.warn(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                        "WhatsApp delivery failure of %s for phone number %s skipped in a webhook for binding %d"
                                .formatted(status.messageId(), received.phoneNumberId(), routed.id));
            } else if (InboundEventDedup.firstSeen("wa-status:" + status.messageId() + ":failed")) {
                recordFailedStatus(owner, status);
            }
        }
    }

    /** JCLAW-1411: Meta could not deliver a reply; statuses touch no conversation state. */
    private static void recordFailedStatus(WhatsAppBinding binding, WhatsAppDeliveryStatus status) {
        var detail = "no error detail";
        if (status.errorCode() != null || status.errorTitle() != null || status.errorDetails() != null) {
            detail = "Meta error %s: %s%s".formatted(
                    status.errorCode() != null ? status.errorCode() : "(no code)",
                    status.errorTitle() != null ? status.errorTitle() : "(no title)",
                    status.errorDetails() != null ? " — " + status.errorDetails() : "");
        }
        EventLogger.warn(CATEGORY_CHANNEL, String.valueOf(binding.agent.id), CHANNEL_WHATSAPP,
                "WhatsApp reply to %s was not delivered (%s)".formatted(
                        status.recipientId() != null ? status.recipientId() : "unknown recipient", detail));
        Tx.run(() -> WhatsAppBinding.recordDeliveryFailure(binding.id,
                status.timestamp() != null ? status.timestamp() : AppClock.now(),
                status.errorCode(), status.errorTitle()));
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }
}
