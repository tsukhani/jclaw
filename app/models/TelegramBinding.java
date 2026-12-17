package models;

import channels.ChannelTransport;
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
import org.hibernate.annotations.DynamicUpdate;
import services.ConfigService;
import services.Tx;
import utils.CredentialCipher;

import java.util.List;

/**
 * One Telegram bot bound to one JClaw agent for messages from exactly one
 * Telegram user. The 1:1:1 model (bot ↔ agent, bot ↔ user) replaces the pre-v0.9.23
 * shared-bot + allowlist design: now each user has a private bot that only reaches
 * the agent the operator wired it to.
 *
 * <p>Inbound routing is binding-first: the polling runner (or webhook controller)
 * identifies the binding by the bot token that received the update, gates the
 * sender through {@link channels.TelegramAccessPolicy}, and dispatches to
 * {@link #agent} directly — bypassing {@link agents.AgentRouter}'s 3-tier fallback
 * for the telegram channel.
 */
@Entity
@Table(name = "telegram_binding", indexes = {
        @Index(name = "idx_telegram_binding_user", columnList = "telegram_user_id")
})
// JCLAW-204: Hibernate L2 cache via Caffeine. The polling-runner hot path
// calls findById per inbound message; annotating here gives the same
// transparent caching that Agent enjoys (JCLAW-205).
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
// JCLAW-1455: an update writes only the changed columns, so a credential that will not decrypt (read as null) survives it.
@DynamicUpdate
public class TelegramBinding extends AgentBoundBinding {

    /**
     * Bot token as issued by BotFather, e.g. {@code 123456:ABC-DEF...}. Telegram
     * enforces global uniqueness on its side; we mirror that with a DB constraint on
     * {@link #botTokenLookup} so accidental double-binds (same operator adding the
     * same token twice) fail fast.
     */
    @Column(name = "bot_token", nullable = false, columnDefinition = "TEXT")
    @Convert(converter = BindingCredentialConverter.TelegramBotToken.class)
    @JsonIgnore // JCLAW-730: credential — never serialize in the clear (see maskedBotToken()).
    public String botToken;

    /** HMAC of {@link #botToken} (JCLAW-1455): the stored token is encrypted under a random IV, so it is matched here. */
    @Column(name = "bot_token_lookup", length = 64, unique = true)
    @JsonIgnore
    public String botTokenLookup;

    /**
     * Numeric Telegram user id (string-typed because the Telegram SDK exposes it
     * that way and our comparisons stay stringwise). Peer-level authorization: a DM
     * is served only when {@code from.id} equals this value.
     */
    @Column(name = "telegram_user_id", nullable = false)
    public String telegramUserId;

    /**
     * The bot's {@code @}-handle without the {@code @}, learned from a {@code getMe} JClaw already makes: the first
     * inbound message's {@link channels.TelegramBotIdentity#resolve} and the binding's health probe. The Queue panel
     * names the bot with it (JF-889). Null until one succeeds, and again once the token changes. Nullable, so the
     * ALTER on a populated table needs no {@code @ColumnDefault}.
     */
    @Column(name = "bot_username")
    public String botUsername;

    @Column(nullable = false)
    public ChannelTransport transport = ChannelTransport.POLLING;

    /**
     * Shared secret for webhook transport; null for polling bindings. Auto-
     * generated (JCLAW-339) — the operator never types it. JCLAW-784: sent to
     * Telegram only as the {@code secret_token} (verified via the
     * {@code X-Telegram-Bot-Api-Secret-Token} header), no longer a URL segment.
     */
    @Column(name = "webhook_secret", columnDefinition = "TEXT")
    @Convert(converter = BindingCredentialConverter.TelegramWebhookSecret.class)
    @JsonIgnore // JCLAW-730: credential — never serialize in the clear (see maskedWebhookSecret()).
    public String webhookSecret;

    /**
     * Public base URL (scheme + host, no path) Telegram should reach this
     * instance at, e.g. {@code https://host.tailnet.ts.net}. The fixed contract
     * path {@code /api/webhooks/telegram/{id}} is appended when building the full
     * webhook URL for display and registration (JCLAW-784: the secret is the
     * {@code secret_token} header, not a URL segment). Null for polling bindings.
     */
    @Column(name = "webhook_base_url")
    public String webhookBaseUrl;

    /**
     * JCLAW-378: per-binding override for the reply-targeting policy. NULL falls
     * back to the JVM-wide {@code telegram.replyTo.mode} config default — so
     * existing bindings behave unchanged. Accepted values mirror
     * {@link channels.TelegramChannel}'s reply-mode constants:
     * {@code off} | {@code first} | {@code all}. Resolved at the send path via
     * {@link channels.TelegramChannel#effectiveReplyToMode(String)}.
     */
    @Column(name = "reply_to_mode")
    public String replyToMode;

    /**
     * JCLAW-378: per-binding override for the delivery-failure notifier policy.
     * NULL falls back to the JVM-wide {@code telegram.notifier.policy} config
     * default. Accepted values: {@code reply} (send the user a "couldn't
     * deliver" message) | {@code silent} (suppress it; the failure is still
     * logged). Resolved in {@link channels.TelegramStreamingSink}'s
     * delivery-failure path.
     */
    @Column(name = "error_reply_policy")
    public String errorReplyPolicy;

    /**
     * JCLAW-378: per-binding override for the per-conversation delivery-failure
     * notifier cooldown window, in milliseconds. NULL falls back to the
     * JVM-wide {@code telegram.notifier.cooldownMs} config default. A non-positive
     * stored value is treated as absent by the resolver (falls back to config).
     */
    @Column(name = "notifier_cooldown_ms")
    public Long notifierCooldownMs;

    public static TelegramBinding findByBotToken(String botToken) {
        return findByBotToken(botToken, CredentialCipher.current());
    }

    /** {@link #findByBotToken(String)} under {@code cipher}'s lookups. */
    public static TelegramBinding findByBotToken(String botToken, CredentialCipher cipher) {
        if (botToken == null) return null;
        return TelegramBinding.find("botTokenLookup IN (?1)", cipher.lookups(botToken)).first();
    }

    /** Why a binding whose stored bot token will not decrypt (it reads as null) cannot send. */
    public static String unreadableBotToken(String agentName) {
        return "The Telegram bot token for agent '" + agentName + "' cannot be decrypted with this installation's "
                + "secret; re-enter it in Channels → Telegram.";
    }

    @PrePersist
    @PreUpdate
    void sealBotTokenLookup() {
        // A token that will not decrypt reads as null: the boot pass computes its lookup once the right secret is back.
        botTokenLookup = botToken == null ? null : CredentialCipher.current().lookup(botToken);
    }

    /**
     * JCLAW-378: the per-binding setting overrides, as a thread-safe snapshot.
     * Each field is the binding's override or null when the binding falls back
     * to the global config default. {@code cooldownMs} carries a stored value
     * only when it is strictly positive — a non-positive stored value is
     * normalized to null here so the resolver treats it as "use the config
     * default".
     *
     * @param replyToMode      reply-targeting override ({@code off|first|all}) or null
     * @param errorReplyPolicy notifier policy override ({@code reply|silent}) or null
     * @param cooldownMs        notifier cooldown override in ms (>0) or null
     */
    public record SettingOverrides(String replyToMode, String errorReplyPolicy, Long cooldownMs) {
        /** Empty snapshot — every field null, so every consumer falls back to config. */
        public static final SettingOverrides EMPTY = new SettingOverrides(null, null, null);
    }

    /**
     * JCLAW-378: look up the per-binding {@link SettingOverrides} for a bot token,
     * from any thread context. Returns {@link SettingOverrides#EMPTY} when the
     * token is blank or no binding exists, so callers never need a null check —
     * a missing binding resolves to "use config defaults everywhere". Wrapped in
     * {@link services.Tx} because the streaming/send paths run on virtual threads
     * with no ambient JPA transaction.
     */
    public static SettingOverrides overridesForToken(String botToken) {
        if (botToken == null || botToken.isBlank()) return SettingOverrides.EMPTY;
        return Tx.run(() -> {
            var b = findByBotToken(botToken);
            if (b == null) return SettingOverrides.EMPTY;
            Long cd = (b.notifierCooldownMs != null && b.notifierCooldownMs > 0)
                    ? b.notifierCooldownMs : null;
            return new SettingOverrides(b.replyToMode, b.errorReplyPolicy, cd);
        });
    }

    public static TelegramBinding findByAgent(Agent agent) {
        return TelegramBinding.find("agent", agent).first();
    }

    /**
     * Resolve a Telegram binding by walking the {@link Agent#parentAgent} chain
     * (JCLAW-723: shared logic in {@link AgentBoundBinding#findByAgentOrAncestor}).
     * Delivery-side inheritance so a subagent's outbound
     * {@code message(channel="telegram", ...)} reaches the bot its root ancestor
     * owns. CRUD callers must keep using {@link #findByAgent} (exact row identity).
     */
    public static TelegramBinding findByAgentOrAncestor(Agent agent) {
        return findByAgentOrAncestor(agent, TelegramBinding::findByAgent);
    }

    public static TelegramBinding findEnabledByAgentAndUser(Agent agent, String telegramUserId) {
        return TelegramBinding.find(
                "agent = ?1 AND telegramUserId = ?2 AND enabled = true",
                agent, telegramUserId).first();
    }

    public static List<TelegramBinding> findAllEnabled() {
        return TelegramBinding.find("enabled = true").fetch();
    }

    public static List<TelegramBinding> findAllEnabledByTransport(ChannelTransport transport) {
        return TelegramBinding.find("enabled = true AND transport = ?1", transport).fetch();
    }

    /**
     * JCLAW-372: resolve the agent that should serve a given forum topic.
     * Returns the {@link TelegramTopicBinding} override agent when this
     * (chatId, threadId) is mapped, otherwise this binding's default
     * {@link #agent}. A null {@code threadId} (a non-topic message) always
     * resolves to the default — a non-topic message has no topic to override.
     *
     * <p>Pure and queryable: it reads one row via
     * {@link TelegramTopicBinding#findByBindingAndTopic} and never mutates.
     * Never returns null for a persisted binding (the default agent is
     * non-null by schema).
     *
     * <p>Consulted per inbound message (JCLAW-377) by both Telegram dispatch
     * paths — {@link channels.TelegramPollingRunner} and
     * {@link controllers.WebhookTelegramController}: the resolved agent runs the
     * turn, while the {@code TelegramStreamingSink} keeps the binding's default
     * identity (the override only changes which agent runs the turn).
     */
    public Agent resolveAgentForTopic(String chatId, Integer threadId) {
        var override = TelegramTopicBinding.findByBindingAndTopic(this, chatId, threadId);
        return override != null ? override.agent : agent;
    }

    /** JCLAW-730: masked {@link #botToken} for any display/log path — the raw
     *  field is {@code @JsonIgnore} so callers reach for this safe form. */
    public String maskedBotToken() {
        return mask(botToken);
    }

    /** JCLAW-730: masked {@link #webhookSecret} for any display/log path. */
    public String maskedWebhookSecret() {
        return mask(webhookSecret);
    }

    /** None of the secret's characters, as {@code ConfigService.maskValue} reads one back; blank/null → null. */
    private static String mask(String secret) {
        return secret == null || secret.isBlank() ? null : ConfigService.SECRET_MASK;
    }
}
