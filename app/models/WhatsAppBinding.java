package models;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.Cache;
import org.hibernate.annotations.CacheConcurrencyStrategy;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.DynamicUpdate;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.ConfigService;
import utils.CredentialCipher;

import java.time.Instant;
import java.util.List;

/**
 * One WhatsApp presence bound to one JClaw agent (JCLAW-444). Mirrors
 * {@link SlackBinding}/{@link TelegramBinding}'s per-agent model: each agent
 * owns its own WhatsApp credentials, so multiple WhatsApp bots can coexist on
 * one instance, one per agent. Replaces the pre-444 app-global
 * {@code ChannelConfig("whatsapp")} (single Cloud-API token) as the source
 * of truth.
 *
 * <p>A binding carries a {@link WhatsAppTransport}: {@link WhatsAppTransport#CLOUD_API}
 * stores Cloud-API credentials ({@link #phoneNumberId} + {@link #accessToken},
 * with {@link #appSecret}/{@link #verifyToken} for the inbound webhook);
 * {@link WhatsAppTransport#WHATSAPP_WEB} carries no credentials at create time —
 * it's QR-paired later (JCLAW-448), so those columns stay null.
 */
@Entity
@Table(name = "whatsapp_binding", indexes = {
        @Index(name = "idx_whatsapp_binding_phone", columnList = "phone_number_id")
})
// Mirror SlackBinding/TelegramBinding (JCLAW-204/441): the inbound hot path
// resolves a binding per event, so L2-cache this entity for the same transparent
// caching the sibling bindings enjoy.
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
// JCLAW-1455: an update writes only the changed columns, so a credential that will not decrypt (read as null) survives it.
@DynamicUpdate
public class WhatsAppBinding extends AgentBoundBinding {

    /**
     * CLOUD_API = Meta's official Cloud API (the foundation default — what the
     * pre-444 app-global path used). WHATSAPP_WEB = the unofficial QR-paired
     * Cobalt stack (JCLAW-448), ban-warned in the UI.
     */
    @Column(nullable = false)
    public WhatsAppTransport transport = WhatsAppTransport.CLOUD_API;

    /**
     * Cloud-API phone number id (the WABA number's id on Meta's side), the
     * binding's outbound sender and the key the inbound webhook routes on
     * (JCLAW-446). Globally unique on Meta's side; we mirror that with a DB
     * constraint. Null for WHATSAPP_WEB bindings (multiple nulls are allowed by
     * the unique index).
     */
    @Column(name = "phone_number_id", unique = true)
    public String phoneNumberId;

    /** Cloud-API access token (Bearer) for Graph API calls. Null for WHATSAPP_WEB. */
    @Column(name = "access_token", columnDefinition = "TEXT")
    @Convert(converter = BindingCredentialConverter.WhatsAppAccessToken.class)
    @JsonIgnore // JCLAW-730: credential — never serialize in the clear (see maskedAccessToken()).
    public String accessToken;

    /**
     * Cloud-API app secret for HMAC-SHA256 verification of the inbound webhook
     * (JCLAW-446). Null for WHATSAPP_WEB (and may be null on a Cloud-API binding
     * until the operator completes setup).
     */
    @Column(name = "app_secret", columnDefinition = "TEXT")
    @Convert(converter = BindingCredentialConverter.WhatsAppAppSecret.class)
    @JsonIgnore // JCLAW-730: credential — never serialize in the clear (see maskedAppSecret()).
    public String appSecret;

    /**
     * Operator-chosen token echoed back on Meta's GET hub-verification challenge
     * (JCLAW-446). Null for WHATSAPP_WEB.
     */
    @Column(name = "verify_token", columnDefinition = "TEXT")
    @Convert(converter = BindingCredentialConverter.WhatsAppVerifyToken.class)
    @JsonIgnore // JCLAW-730: shared secret — never serialize in the clear (see maskedVerifyToken()).
    public String verifyToken;

    /** HMAC of {@link #verifyToken} (JCLAW-1455): the stored token is encrypted under a random IV, so it is matched here. */
    @Column(name = "verify_token_lookup", length = 64)
    @JsonIgnore
    public String verifyTokenLookup;

    /**
     * The JID of the account a WhatsApp-Web binding paired as — the bot's own
     * identity, used for group mention-gating, paired state and proactive sends;
     * never an owner. Null for Cloud-API bindings and until pairing completes. The
     * column keeps its pre-JCLAW-1408 name: every value in it was written by pairing.
     */
    @Column(name = "owner_jid")
    public String pairedJid;

    /**
     * WhatsApp-Web DM owner (E.164, {@code +<digits>}): with it set only that number
     * gets direct-message replies (see {@link channels.WhatsAppAccessPolicy}). Ignored
     * on Cloud-API bindings. Nullable.
     */
    @Column(name = "owner_number")
    public String ownerNumber;

    /**
     * Cloud-API proactive-send recipient (E.164), the agent's per-agent outbound
     * destination for {@code message(channel="whatsapp")} when there's no explicit
     * target and no live conversation peer (JCLAW-425). A Cloud-API business number
     * has no single inherent recipient — it receives from many customers — so the
     * operator configures the one the agent should proactively reach (typically
     * their own phone for a personal assistant). DESTINATION ONLY, not access
     * control: Cloud-API inbound stays open (see {@link channels.WhatsAppAccessPolicy}).
     * The WhatsApp-Web analog is {@link #ownerNumber}; null for WHATSAPP_WEB. An
     * out-of-window proactive send to it uses {@link #templateName}/{@link
     * #templateLanguage}. Nullable, so the ALTER on a populated table needs no
     * {@code @ColumnDefault}.
     */
    @Column(name = "default_target")
    public String defaultTarget;

    /**
     * Meta's verified business name for this Cloud-API number, resolved by the
     * {@link channels.WhatsAppCloudApiProbe} at create/update and cached for
     * display (JCLAW-445). Nullable — null for WHATSAPP_WEB bindings and until a
     * successful probe runs. No {@code @ColumnDefault}: the column is nullable, so
     * the ALTER on a populated table is safe.
     */
    @Column(name = "verified_name")
    public String verifiedName;

    /**
     * Meta's human-readable {@code display_phone_number} for this Cloud-API number,
     * cached alongside {@link #verifiedName} from the probe (JCLAW-445). Nullable —
     * see {@link #verifiedName} for the rationale.
     */
    @Column(name = "display_phone_number")
    public String displayPhoneNumber;

    /**
     * Pre-approved message-template name used for business-initiated outbound that
     * falls OUTSIDE the 24h customer-service window (JCLAW-447). Null when the
     * operator hasn't configured one — out-of-window sends then log a warning and
     * best-effort send free-form (which Meta will reject, but the failure is the
     * operator's to resolve). Cloud-API-only; null for WHATSAPP_WEB. Nullable, so
     * the ALTER on a populated table needs no {@code @ColumnDefault}.
     */
    @Column(name = "template_name")
    public String templateName;

    /**
     * BCP-47 language/locale code for {@link #templateName} (e.g. {@code en_US}).
     * Defaults to {@code en_US} at send time when null but a template name is set.
     */
    @Column(name = "template_language")
    public String templateLanguage;

    /**
     * Whether a new message stops the running reply to its sender's last one, so that one reply answers both (JF-1823).
     * Here rather than on the conversation, as on Telegram and Slack: a Cloud-API binding has no owner, so nobody could
     * type {@code /interrupt off} in a customer's chat. Off unless turned on, for the same customers.
     */
    @Column(name = "new_message_interrupts", nullable = false)
    @ColumnDefault("false")
    public boolean newMessageInterrupts;

    /** When Meta last refused or failed to deliver a reply on this binding (JCLAW-1411). Nullable. */
    @Column(name = "last_delivery_failure_at")
    public Instant lastDeliveryFailureAt;

    /** Meta's error code for {@link #lastDeliveryFailureAt}; null when Meta gave none. */
    @Column(name = "last_delivery_failure_code")
    public Integer lastDeliveryFailureCode;

    /** Meta's error title (a send refusal's {@code error.message}), truncated to 255. */
    @Column(name = "last_delivery_failure_title")
    public String lastDeliveryFailureTitle;

    /**
     * Record a delivery failure on the binding, unless the stored one is newer: the time never
     * moves backwards, so a replayed or late status cannot regress the card. Bulk JPQL, so it
     * neither overwrites a concurrent operator edit with a stale row nor bumps {@code updatedAt}.
     * The caller supplies the transaction.
     */
    public static void recordDeliveryFailure(Long bindingId, Instant at,
                                             @Nullable Integer code, @Nullable String title) {
        JPA.em().createQuery("""
                        UPDATE WhatsAppBinding b SET b.lastDeliveryFailureAt = :at,
                            b.lastDeliveryFailureCode = :code, b.lastDeliveryFailureTitle = :title
                        WHERE b.id = :id AND (b.lastDeliveryFailureAt IS NULL OR b.lastDeliveryFailureAt <= :at)""")
                .setParameter("at", at)
                .setParameter("code", code)
                .setParameter("title", title != null && title.length() > 255 ? title.substring(0, 255) : title)
                .setParameter("id", bindingId)
                .executeUpdate();
    }

    public static WhatsAppBinding findByAgent(Agent agent) {
        return WhatsAppBinding.find("agent", agent).first();
    }

    /**
     * Resolve a Cloud-API binding by its {@link #phoneNumberId}. Used by the CRUD
     * controller's uniqueness guard (JCLAW-444) and the inbound webhook router
     * (JCLAW-446), which keys on the {@code phone_number_id} in the payload.
     */
    public static WhatsAppBinding findByPhoneNumberId(String phoneNumberId) {
        if (phoneNumberId == null || phoneNumberId.isBlank()) return null;
        return WhatsAppBinding.find("phoneNumberId", phoneNumberId).first();
    }

    /**
     * Resolve a WhatsApp binding by walking the {@link Agent#parentAgent} chain
     * (JCLAW-723: shared logic in {@link AgentBoundBinding#findByAgentOrAncestor}).
     * Delivery-side inheritance so a subagent's outbound
     * {@code message(channel="whatsapp", ...)} reaches the number its root ancestor
     * owns. CRUD callers must keep using {@link #findByAgent} (exact row identity).
     */
    public static WhatsAppBinding findByAgentOrAncestor(Agent agent) {
        return findByAgentOrAncestor(agent, WhatsAppBinding::findByAgent);
    }

    /**
     * Resolve a Cloud-API binding by its operator-chosen {@link #verifyToken} —
     * used by the inbound webhook's GET hub-verification challenge (JCLAW-446),
     * which has no {@code phone_number_id} to route on. Returns the first enabled
     * match (the token is operator-unique in practice; multiple bindings sharing
     * one token would be a misconfiguration). Null/blank token → null.
     */
    public static WhatsAppBinding findByVerifyToken(String verifyToken) {
        return findByVerifyToken(verifyToken, CredentialCipher.current());
    }

    /** {@link #findByVerifyToken(String)} under {@code cipher}'s lookups. */
    public static WhatsAppBinding findByVerifyToken(String verifyToken, CredentialCipher cipher) {
        if (verifyToken == null || verifyToken.isBlank()) return null;
        return WhatsAppBinding.find(
                "verifyTokenLookup IN (?1) and enabled = true", cipher.lookups(verifyToken)).first();
    }

    @PrePersist
    @PreUpdate
    void sealVerifyTokenLookup() {
        // A token that will not decrypt reads as null: the boot pass computes its lookup once the right secret is back.
        verifyTokenLookup = verifyToken == null ? null : CredentialCipher.current().lookup(verifyToken);
    }

    public static List<WhatsAppBinding> findAllEnabled() {
        return WhatsAppBinding.find("enabled = true").fetch();
    }

    /**
     * All enabled bindings on a given transport. Used by the WhatsApp-Web
     * connection runner (JCLAW-449) to reconcile live Cobalt sessions, mirroring
     * {@link SlackBinding#findAllEnabledByTransport}.
     */
    public static List<WhatsAppBinding> findAllEnabledByTransport(WhatsAppTransport transport) {
        return WhatsAppBinding.find("enabled = true and transport = ?1", transport).fetch();
    }

    /** JCLAW-730: masked {@link #accessToken} for any display/log path — the raw
     *  field is {@code @JsonIgnore} so callers reach for this safe form. */
    public String maskedAccessToken() {
        return mask(accessToken);
    }

    /** JCLAW-730: masked {@link #appSecret} for any display/log path. */
    public String maskedAppSecret() {
        return mask(appSecret);
    }

    /**
     * Where a proactive send with no explicit or conversation target goes: for
     * WhatsApp-Web the owner number as a phone JID, else the paired account itself;
     * for Cloud-API the {@link #defaultTarget}. Null when none is configured.
     */
    public String proactiveTarget() {
        if (transport != WhatsAppTransport.WHATSAPP_WEB) return defaultTarget;
        if (ownerNumber == null || ownerNumber.isBlank()) return pairedJid;
        return ownerNumber.replaceAll("\\D", "") + "@s.whatsapp.net";
    }

    /** JCLAW-730: masked {@link #verifyToken} for any display/log path. */
    public String maskedVerifyToken() {
        return mask(verifyToken);
    }

    /** None of the secret's characters, as {@code ConfigService.maskValue} reads one back; blank/null → null. */
    private static String mask(String secret) {
        return secret == null || secret.isBlank() ? null : ConfigService.SECRET_MASK;
    }
}
