package channels;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.JsonObject;
import models.Agent;
import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.MessageEntity;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.Venue;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.location.Location;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.messageorigin.MessageOrigin;
import org.telegram.telegrambots.meta.api.objects.messageorigin.MessageOriginChannel;
import org.telegram.telegrambots.meta.api.objects.messageorigin.MessageOriginChat;
import org.telegram.telegrambots.meta.api.objects.messageorigin.MessageOriginHiddenUser;
import org.telegram.telegrambots.meta.api.objects.messageorigin.MessageOriginUser;
import org.telegram.telegrambots.meta.api.objects.stickers.Sticker;
import services.AttachmentService;
import services.ConfigService;
import services.EventLogger;
import services.ReminderDispatcher;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Telegram inbound-update parsing, extracted from {@link TelegramChannel} in
 * JCLAW-151. Pure static functions: turn a Bot API {@link Update} (or raw
 * {@link JsonObject}) into an {@link InboundMessage} / {@link InboundCallback},
 * apply the inbound size gate ({@link #prepareInboundAttachments}),
 * and decide bot-addressed / wake-word gating. Holds no per-token state; the
 * one network touch (attachment download) is delegated back through
 * {@link TelegramChannel#forToken}.
 */
public final class TelegramInboundParser {

    private static final ObjectMapper JACKSON = new ObjectMapper();
    private static final String LOG_CATEGORY = "channel";
    private static final String CHANNEL_NAME = "telegram";
    private static final String UNKNOWN_SENDER = "an unknown sender";

    private TelegramInboundParser() {}

    /**
     * JCLAW-136: apply the size gate to {@code message.attachments()},
     * then download each pending attachment into the agent's workspace
     * staging directory. Shared by the webhook controller and polling
     * runner — both route user uploads through the same rejection + stage
     * pipeline so behavior stays identical regardless of delivery mode.
     *
     * <p>On any rejection (size exceeded, network/API
     * failure) sends a user-visible reply, logs at warn, and returns
     * {@code null} so the caller can bail out. On success returns a
     * (possibly empty) list of {@link services.AttachmentService.Input}
     * whose shape is identical to what the web upload path produces — the
     * runner handles both origins uniformly.
     */
    // S1168: null is the deliberate "rejected, helper already replied + logged"
    // sentinel — callers explicitly `if (inputs == null) return` to abort the
    // turn. An empty list, by contrast, means "no attachments to process,
    // continue with text only" — they are semantically distinct outcomes.
    @SuppressWarnings("java:S1168")
    public static @Nullable List<AttachmentService.Input> prepareInboundAttachments(
            String sendToken, String sendChatId, Agent sendAgent, InboundMessage message) {
        if (message.attachments().isEmpty()) return List.of();

        // JCLAW-165 / JCLAW-215: audio and images are universally accepted —
        // text-only models get a transcript / caption text part (via the
        // transcription + captioning pipelines), audio-/vision-capable models
        // get native input_audio / image_url. No model-side gate; the rest of
        // the pipeline (VisionAudioAssembler.userMessageFor) handles the downgrade.

        var inputs = new ArrayList<AttachmentService.Input>(
                message.attachments().size());
        for (var pending : message.attachments()) {
            switch (TelegramFileDownloader.download(sendToken, pending, sendAgent.name)) {
                case TelegramFileDownloader.Ok(var input) -> inputs.add(input);
                case TelegramFileDownloader.SizeExceeded(var actualBytes, var limit) -> {
                    TelegramChannel.forToken(sendToken).sendText(sendChatId,
                            "That file is too large — Telegram bots can only accept up to %d MB.".formatted(
                                    TelegramFileDownloader.MAX_FILE_BYTES / (1024 * 1024)));
                    EventLogger.warn(LOG_CATEGORY, sendAgent.name, CHANNEL_NAME,
                            "Rejected upload: %d bytes exceeds %d limit".formatted(actualBytes, limit));
                    return null;
                }
                case TelegramFileDownloader.DownloadFailed(var reason) -> {
                    TelegramChannel.forToken(sendToken).sendText(sendChatId,
                            "Sorry, I couldn't download your file from Telegram.");
                    // JCLAW-730: a download reason is built from raw IO exception
                    // messages that often embed the request URL, and Telegram URLs
                    // carry the bot token — strip it before it reaches the warn log.
                    EventLogger.warn(LOG_CATEGORY, sendAgent.name, CHANNEL_NAME,
                            "Download failed: %s".formatted(redact(reason, sendToken)));
                    return null;
                }
            }
        }
        return inputs;
    }

    /**
     * JCLAW-730: strip the bot token from a message before it is logged. Telegram
     * network/IO failures surface the request URL in their message, and Telegram
     * URLs embed the bot token ({@code .../bot<token>/...}). Mirrors the redaction
     * {@link TelegramWebhookRegistrar} applies on its probe-failure path.
     */
    private static String redact(@Nullable String s, @Nullable String token) {
        if (s == null) return "";
        return (token == null || token.isEmpty()) ? s : s.replace(token, "<token>");
    }

    /** Parse a Gson {@link JsonObject} update (webhook payload) into {@link InboundMessage}. */
    public static @Nullable InboundMessage parseUpdate(JsonObject update) {
        try {
            Update sdk = JACKSON.readValue(update.toString(), Update.class);
            return parseUpdate(sdk);
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, CHANNEL_NAME,
                    "Update parse error: %s".formatted(e.getMessage()));
            return null;
        }
    }

    /**
     * Parse an SDK {@link Update} (polling runner source) into {@link InboundMessage}.
     *
     * <p>JCLAW-136: accepts messages with attachments (photo, voice, audio,
     * document, video, video_note) in addition to plain text. When the user
     * uploads a file, {@code msg.hasText()} is false — the typed prose lives
     * in {@code msg.getCaption()} instead. The returned InboundMessage
     * populates {@code text} from caption-then-text (empty when neither) and
     * populates {@code attachments} with one {@link PendingAttachment} per
     * media field present. Returns {@code null} only when the update has
     * neither text nor caption nor any recognizable attachment.
     *
     * <p>JCLAW-367: this single-arg form has no bot identity to resolve
     * {@code @mention} / {@code text_mention} / {@code /cmd@botname} against,
     * so {@link InboundMessage#botMentioned()} only fires on the
     * identity-independent signal (a reply to a bot message that the SDK can
     * see). Prefer {@link #parseUpdate(Update, String, Long)} where the
     * caller knows the bot's username/id; the kept single-arg overload exists
     * so existing call sites compile unchanged.
     */
    public static @Nullable InboundMessage parseUpdate(Update update) {
        return parseUpdate(update, null, null);
    }

    /**
     * JCLAW-367: identity-aware parse. {@code botUsername} (the bot's
     * {@code @}-handle, without the leading {@code @}; null if unknown) and
     * {@code botUserId} (the bot's numeric Telegram user id; null if unknown)
     * let the entity scan decide whether a {@code mention} / {@code text_mention}
     * / {@code bot_command@suffix} addresses <i>this</i> bot. Entity OFFSETS are
     * used, never substring search, so an {@code @handle} or {@code /cmd}
     * appearing inside a URL or code span never false-positives.
     *
     * <p>The bot user id is derivable from the bot token (Telegram tokens are
     * {@code <bot_id>:<hash>}) by the caller; the username is only known after
     * a {@code getMe} call. When neither is supplied this degrades exactly to
     * {@link #parseUpdate(Update)}'s best-effort behavior.
     */
    public static @Nullable InboundMessage parseUpdate(Update update, @Nullable String botUsername,
                                                       @Nullable Long botUserId) {
        if (update == null || update.getMessage() == null) return null;
        Message msg = update.getMessage();

        String chatId = String.valueOf(msg.getChatId());
        String chatType = msg.getChat() != null ? msg.getChat().getType() : null;
        String fromId = null;
        String fromUsername = null;
        String fromDisplayName = null;
        if (msg.getFrom() != null) {
            fromId = String.valueOf(msg.getFrom().getId());
            fromUsername = msg.getFrom().getUserName();
            fromDisplayName = displayNameOf(msg.getFrom());
        }

        var attachments = new ArrayList<PendingAttachment>();
        collectPhotoAttachment(msg, attachments);
        collectAudioAttachments(msg, attachments);
        collectFileAttachments(msg, attachments);
        // JCLAW-366: a static WEBP sticker stages as an image attachment;
        // animated/video stickers stage nothing (placeholder note only).
        collectStickerAttachment(msg, attachments);

        // Caption wins over plain-text when both exist is impossible per
        // Telegram's shape — a given Message carries either text or caption,
        // never both. Pick whichever is populated; empty string is fine
        // (means "user attached a file with no prose context").
        String text = pickInboundText(msg);

        // JCLAW-366: stickers, location, and venue messages carry no text and
        // (for animated/video stickers, location, venue) no downloadable
        // attachment, so they previously hit the empty-drop below. Surface
        // each as a text context note so the turn is no longer discarded.
        String note = inboundContextNote(msg);
        if (!note.isEmpty()) {
            text = text.isEmpty() ? note : text + "\n" + note;
        }

        boolean botMentioned = detectBotAddressed(msg, botUsername, botUserId);

        String mediaGroupId = msg.getMediaGroupId();

        // JCLAW-368: capture the inbound message id verbatim, and the
        // forum-topic thread id only when this message is actually scoped to
        // a topic. Telegram populates message_thread_id on non-topic replies
        // too; gating on isTopicMessage keeps the field null for plain
        // (non-topic) messages, which is the contract this record promises.
        Integer messageId = msg.getMessageId();
        Integer messageThreadId = msg.isTopicMessage() ? msg.getMessageThreadId() : null;

        // JCLAW-366: fold the replied-to / natively-quoted context into a
        // supplemental block carried alongside (not inside) text.
        String replyContext = buildReplyContext(msg, botUserId);
        var senderId = msg.getFrom() != null ? msg.getFrom().getId() : null;
        boolean quotesOutsideText = quotesOutsideText(msg, replyContext, senderId);
        Integer botMessageRepliedTo = quotesOutsideText ? botMessageRepliedTo(msg, botUserId) : null;
        boolean forwardsOutsideText = isForwarded(msg) && !originIs(msg.getForwardOrigin(), senderId);

        // Fully empty updates (no text, no caption, no attachment, no
        // sticker/location/venue note) are nothing we can act on — drop as
        // before. A reply with no body of its own (replyContext only) is not
        // actionable on its own, so it does not keep the turn alive.
        if (text.isEmpty() && attachments.isEmpty()) return null;
        // A forwarded command still runs as the command (JF-717), and the dispatcher matches its first token.
        if (isForwarded(msg) && !QuotedReply.isCommand(text)) {
            text = QuotedReply.forwardBlock(forwardSource(msg.getForwardOrigin(), botUserId, senderId), text);
        }

        return new InboundMessage(chatId, chatType, text, fromId, fromUsername,
                fromDisplayName, botMentioned, attachments, mediaGroupId,
                messageId, messageThreadId, replyContext, quotesOutsideText, forwardsOutsideText,
                botMessageRepliedTo);
    }

    /**
     * Build a human-readable display name from a Telegram {@link User} for
     * transcript attribution (JCLAW-367): "First Last" when names are present,
     * falling back to the {@code @}-handle, else null. Telegram guarantees a
     * non-blank first name on real users, but a defensive trim keeps the
     * result clean for edge shapes.
     */
    private static @Nullable String displayNameOf(User user) {
        var sb = new StringBuilder();
        if (user.getFirstName() != null && !user.getFirstName().isBlank()) {
            sb.append(user.getFirstName().strip());
        }
        if (user.getLastName() != null && !user.getLastName().isBlank()) {
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(user.getLastName().strip());
        }
        if (!sb.isEmpty()) return sb.toString();
        return (user.getUserName() != null && !user.getUserName().isBlank())
                ? user.getUserName().strip() : null;
    }

    /**
     * JCLAW-367: decide whether the bot is directly addressed by {@code msg}.
     * Uses entity offsets (never substring search) so {@code @handle}/{@code /cmd}
     * inside a URL, {@code code} span, or {@code text_link} can't false-positive.
     * Fires on any of:
     * <ul>
     *   <li>a {@code mention} entity whose {@code @handle} (case-insensitively)
     *       equals {@code botUsername};</li>
     *   <li>a {@code text_mention} entity whose embedded {@link User} id equals
     *       {@code botUserId};</li>
     *   <li>a {@code bot_command} entity carrying a {@code @botusername} suffix
     *       that matches {@code botUsername};</li>
     *   <li>a reply to a message authored by the bot itself (matched by
     *       {@code botUserId}, or — when the id is unknown — by the reply
     *       target being authored by any bot, the best-effort fallback).</li>
     * </ul>
     */
    private static boolean detectBotAddressed(Message msg, @Nullable String botUsername,
                                              @Nullable Long botUserId) {
        if (entitiesAddressBot(msg.getText(), safeEntities(msg::getEntities), botUsername, botUserId)
                || entitiesAddressBot(msg.getCaption(), safeEntities(msg::getCaptionEntities), botUsername, botUserId)) {
            return true;
        }
        if (isReplyToBot(msg, botUserId)) return true;
        // JCLAW-387 (B3): operator-configured regex wake-words. If the message
        // body (text or caption) matches any configured pattern, treat the
        // message as addressed to the bot — same access effect as a @mention.
        return matchesWakeWord(msg.getText()) || matchesWakeWord(msg.getCaption());
    }

    // ── JCLAW-387 (B3): configurable regex wake-word patterns ────────────

    /**
     * JCLAW-387 (B3): config key for operator-configured wake-word patterns.
     * Value is a newline-or-comma-separated list of Java regexes; a group
     * message whose text matches any of them is treated as addressed to the bot
     * (see {@link #matchesWakeWord(String)}). Empty / unset disables the feature.
     */
    static final String CFG_MENTION_PATTERNS = TelegramSettings.MENTION_PATTERNS;

    /**
     * Cached compiled wake-word patterns, keyed by the raw config string they
     * were compiled from, so a config change recompiles but a steady config
     * compiles exactly once. {@code volatile} single-slot cache: the hot path
     * reads {@link CompiledPatterns#source} and reuses {@link CompiledPatterns#patterns}
     * when the source is unchanged. An invalid regex is skipped (logged once at
     * compile time), never thrown on the matching hot path.
     */
    // AtomicReference (not a volatile field) per java:S3077: volatile only
    // publishes the reference, not the referent's internals — a thread-safe
    // holder makes the intent explicit. CompiledPatterns is a record holding an
    // immutable pattern list (compileWakeWords returns List.copyOf), so the
    // cached value is genuinely immutable and safely published.
    private static final AtomicReference<CompiledPatterns> wakeWordCache =
            new AtomicReference<>();

    /** Immutable (raw-config, compiled-patterns) pair for the wake-word cache. */
    private record CompiledPatterns(String source, List<Pattern> patterns) {}

    /**
     * JCLAW-387 (B3): true when {@code body} matches any configured wake-word
     * pattern. Returns false on null/blank body or when the feature is off
     * (empty config). Patterns are compiled once and cached (see
     * {@link #wakeWordCache}); an unmatched body or an empty pattern set is a
     * cheap false. Never throws — an invalid regex is dropped at compile time.
     *
     * <p>Public so default-package tests can assert the match / off / invalid-skip
     * contract directly, matching the {@link TelegramChannel#replyToMode()} convention.
     */
    public static boolean matchesWakeWord(@Nullable String body) {
        if (body == null || body.isBlank()) return false;
        var compiled = compiledWakeWords();
        for (var p : compiled) {
            if (p.matcher(body).find()) return true;
        }
        return false;
    }

    /**
     * Resolve the compiled wake-word patterns, recompiling only when the raw
     * config value changes. Reads {@link #CFG_MENTION_PATTERNS} from the
     * Config DB. Splits on newlines and commas, trims, and
     * compiles each non-blank token; an invalid regex is skipped with a warn log
     * (so one bad pattern can't disable the rest, and the hot path never sees a
     * {@link java.util.regex.PatternSyntaxException}).
     */
    private static List<Pattern> compiledWakeWords() {
        var raw = ConfigService.get(CFG_MENTION_PATTERNS, "");
        if (raw == null) raw = "";
        var cached = wakeWordCache.get();
        if (cached != null && cached.source().equals(raw)) return cached.patterns();
        var compiled = compileWakeWords(raw);
        wakeWordCache.set(new CompiledPatterns(raw, compiled));
        return compiled;
    }

    /** Split, trim, and compile the raw wake-word config into patterns, skipping invalid regexes. */
    private static List<Pattern> compileWakeWords(String raw) {
        var out = new ArrayList<Pattern>();
        if (raw.isBlank()) return List.of();
        for (var token : raw.split(TelegramSettings.MENTION_PATTERN_SEPARATOR)) {
            var trimmed = token.trim();
            if (trimmed.isEmpty()) continue;
            try {
                out.add(Pattern.compile(trimmed));
            } catch (PatternSyntaxException e) {
                EventLogger.warn(LOG_CATEGORY, null, CHANNEL_NAME,
                        "Ignoring invalid telegram.mentionPatterns regex %s: %s"
                                .formatted(trimmed, e.getMessage()));
            }
        }
        // Immutable so the cached CompiledPatterns can't be mutated post-publish.
        return List.copyOf(out);
    }

    /**
     * Defensive fetch of the SDK's entity list. telegrambots'
     * {@code Message.getEntities}/{@code getCaptionEntities} eagerly run
     * {@code MessageEntity.computeText}, which substring-slices the body with
     * the raw wire offsets — an entity whose offset/length lies beyond the
     * body throws {@code StringIndexOutOfBoundsException} inside the SDK
     * before our clamped {@link #entitySlice} ever sees it. Update payloads
     * are untrusted input; treat a malformed one as having no entities rather
     * than letting it crash inbound parsing.
     */
    private static List<MessageEntity> safeEntities(Supplier<List<MessageEntity>> getter) {
        try {
            return getter.get();
        } catch (IndexOutOfBoundsException _) {
            return List.of();
        }
    }

    /** Scan each text/entity pair for a mention, text_mention, or bot_command suffix addressing the bot. */
    private static boolean entitiesAddressBot(@Nullable String body, List<MessageEntity> entities,
                                              @Nullable String botUsername, @Nullable Long botUserId) {
        if (body == null || entities == null) return false;
        for (var entity : entities) {
            if (entityAddressesBot(body, entity, botUsername, botUserId)) return true;
        }
        return false;
    }

    private static boolean entityAddressesBot(String body, MessageEntity entity,
                                              @Nullable String botUsername, @Nullable Long botUserId) {
        var type = entity.getType();
        if (type == null) return false;
        return switch (type) {
            case "mention" -> botUsername != null
                    && botUsername.equalsIgnoreCase(stripLeadingAt(entitySlice(body, entity)));
            case "text_mention" -> botUserId != null
                    && entity.getUser() != null
                    && botUserId.equals(entity.getUser().getId());
            case "bot_command" -> commandSuffixMatchesBot(entitySlice(body, entity), botUsername);
            default -> false;
        };
    }

    /**
     * Safe offset-based slice of the entity text. {@link MessageEntity#computeText}
     * is only populated by the SDK's getters in some shapes, so we slice from
     * the offset/length ourselves and clamp to the body bounds to stay robust
     * against malformed offsets.
     */
    private static String entitySlice(String body, MessageEntity entity) {
        if (entity.getOffset() == null || entity.getLength() == null) return "";
        int start = Math.max(0, entity.getOffset());
        int end = Math.min(body.length(), start + Math.max(0, entity.getLength()));
        return start <= end ? body.substring(start, end) : "";
    }

    private static String stripLeadingAt(String s) {
        return s.startsWith("@") ? s.substring(1) : s;
    }

    /**
     * A bot_command entity slice is shaped {@code /cmd} or {@code /cmd@botname}.
     * Returns true only when a {@code @suffix} is present AND matches the bot's
     * own username — a bare {@code /cmd} (no suffix) is not a direct address in
     * a group, so it does not fire the signal here.
     */
    private static boolean commandSuffixMatchesBot(String slice, @Nullable String botUsername) {
        if (botUsername == null) return false;
        int at = slice.indexOf('@');
        if (at < 0) return false;
        return botUsername.equalsIgnoreCase(slice.substring(at + 1));
    }

    /**
     * True when {@code msg} replies to a message the bot itself authored. When
     * {@code botUserId} is known, match the reply target's author by id; when it
     * is unknown (single-arg parse), fall back to "the reply target was authored
     * by a bot" — best-effort, since in a 1:1 binding the only bot in the chat
     * is ours.
     */
    private static boolean isReplyToBot(Message msg, @Nullable Long botUserId) {
        var replyTo = msg.getReplyToMessage();
        if (replyTo == null || replyTo.getFrom() == null) return false;
        var author = replyTo.getFrom();
        if (botUserId != null) return botUserId.equals(author.getId());
        return Boolean.TRUE.equals(author.getIsBot());
    }

    /**
     * JF-717: whether {@code replyContext} quotes words {@code msg}'s sender did not write here, failing closed. Only a
     * reply to the sender's own message in this chat quotes their words: a quote of a message in another chat comes
     * with {@code external_reply} and no {@code reply_to_message}, and Telegram does not say whether a message of the
     * bot's was a reply in this conversation or a task's or another agent's delivery, which
     * {@link TelegramInboundTurn} reads from the ids JClaw recorded (JF-723).
     */
    private static boolean quotesOutsideText(Message msg, @Nullable String replyContext, @Nullable Long senderId) {
        if (replyContext == null) return false;
        var replyTo = msg.getReplyToMessage();
        return replyTo == null || msg.getExternalReplyInfo() != null || !sameChat(replyTo, msg)
                || !writtenBy(replyTo, senderId);
    }

    /**
     * The id of the bot's own message, in this chat, that {@code msg} replies to, or null: only the ids JClaw recorded
     * on sending can say whether it was a reply in the turn's conversation (JF-723). A forward the bot sent carries
     * someone else's words, so it is not one.
     */
    private static @Nullable Integer botMessageRepliedTo(Message msg, @Nullable Long botUserId) {
        var replyTo = msg.getReplyToMessage();
        if (replyTo == null || msg.getExternalReplyInfo() != null || !sameChat(replyTo, msg) || isForwarded(replyTo)
                || !isReplyToBot(msg, botUserId)) {
            return null;
        }
        return replyTo.getMessageId();
    }

    /** Whether {@code message} is {@code userId}'s own words: sent by them and, if a forward, of their own message. */
    private static boolean writtenBy(Message message, @Nullable Long userId) {
        var author = message.getFrom();
        return userId != null && author != null && userId.equals(author.getId())
                && (!isForwarded(message) || originIs(message.getForwardOrigin(), userId));
    }

    /**
     * Completes "Forwarded from …" with where a forward came from, as far as Telegram names it: a forward that carries
     * only the legacy {@code forward_date} names no one.
     */
    private static String forwardSource(@Nullable MessageOrigin origin, @Nullable Long botUserId,
                                        @Nullable Long senderId) {
        return switch (origin) {
            case MessageOriginUser user when user.getSenderUser() != null -> {
                var author = user.getSenderUser();
                if (author.getId().equals(senderId)) yield "me";
                if (author.getId().equals(botUserId)) yield "this bot";
                yield Objects.requireNonNullElse(displayNameOf(author), UNKNOWN_SENDER);
            }
            case MessageOriginHiddenUser hidden when hidden.getSenderUserName() != null
                    && !hidden.getSenderUserName().isBlank() -> hidden.getSenderUserName().strip();
            case MessageOriginChat chat -> chatSource(chat.getSenderChat(), chat.getAuthorSignature());
            case MessageOriginChannel channel -> chatSource(channel.getChat(), channel.getAuthorSignature());
            case null, default -> UNKNOWN_SENDER;
        };
    }

    /** A group or channel by its title, and the admin who signed the post when Telegram names one. */
    private static String chatSource(@Nullable Chat chat, @Nullable String signature) {
        var sb = new StringBuilder(chat != null && "channel".equals(chat.getType()) ? "the channel" : "the group");
        if (chat != null && chat.getTitle() != null && !chat.getTitle().isBlank()) {
            sb.append(" \"").append(chat.getTitle().strip()).append('"');
        }
        if (signature != null && !signature.isBlank()) sb.append(", signed ").append(signature.strip());
        return sb.toString();
    }

    private static boolean originIs(@Nullable MessageOrigin origin, @Nullable Long userId) {
        return userId != null && origin instanceof MessageOriginUser user && user.getSenderUser() != null
                && userId.equals(user.getSenderUser().getId());
    }

    private static boolean sameChat(Message a, Message b) {
        return a.getChat() != null && b.getChat() != null && Objects.equals(a.getChat().getId(), b.getChat().getId());
    }

    /**
     * Whether {@code msg} is a forward. Bot API 7.0+ marks one with {@code forward_origin}; the SDK still fills the
     * legacy {@code forward_date}, so either counts.
     */
    static boolean isForwarded(Message msg) {
        return msg.getForwardOrigin() != null || msg.getForwardDate() != null;
    }

    /**
     * Highest-resolution PhotoSize wins — the array is sorted ascending by
     * Telegram, so the last element is the full-quality original.
     */
    private static void collectPhotoAttachment(Message msg, List<PendingAttachment> attachments) {
        if (!msg.hasPhoto() || msg.getPhoto() == null || msg.getPhoto().isEmpty()) return;
        var sizes = msg.getPhoto();
        var best = sizes.getLast();
        long bytes = best.getFileSize() != null ? best.getFileSize() : 0L;
        attachments.add(new PendingAttachment(
                best.getFileId(), null, "image/jpeg", bytes,
                MessageAttachment.KIND_IMAGE));
    }

    /**
     * Voice notes (OGG Opus) and audio files (mp3/m4a/etc.) both map to
     * KIND_AUDIO. getMimeType is nullable — finalizeAttachment re-sniffs
     * with Tika so we're not relying on Telegram's self-report anyway.
     */
    private static void collectAudioAttachments(Message msg, List<PendingAttachment> attachments) {
        if (msg.getVoice() != null) {
            var v = msg.getVoice();
            long bytes = v.getFileSize() != null ? v.getFileSize() : 0L;
            attachments.add(new PendingAttachment(
                    v.getFileId(), null, v.getMimeType(), bytes,
                    MessageAttachment.KIND_AUDIO));
        }
        if (msg.hasAudio() && msg.getAudio() != null) {
            var a = msg.getAudio();
            long bytes = a.getFileSize() != null ? a.getFileSize() : 0L;
            attachments.add(new PendingAttachment(
                    a.getFileId(), a.getFileName(), a.getMimeType(), bytes,
                    MessageAttachment.KIND_AUDIO));
        }
    }

    /** Documents, videos, and video notes — all map to KIND_FILE, except image/* docs which stay KIND_IMAGE. */
    private static void collectFileAttachments(Message msg, List<PendingAttachment> attachments) {
        if (msg.hasDocument() && msg.getDocument() != null) {
            var d = msg.getDocument();
            long bytes = d.getFileSize() != null ? d.getFileSize() : 0L;
            // A document whose MIME starts with image/ is still an inline
            // image (user uploaded via "File" rather than "Photo" to avoid
            // Telegram's compression). Classify as IMAGE so the multimodal
            // gate applies correctly and the model receives an image part.
            String kind = d.getMimeType() != null && d.getMimeType().startsWith("image/")
                    ? MessageAttachment.KIND_IMAGE
                    : MessageAttachment.KIND_FILE;
            attachments.add(new PendingAttachment(
                    d.getFileId(), d.getFileName(), d.getMimeType(), bytes, kind));
        }
        if (msg.hasVideo() && msg.getVideo() != null) {
            var v = msg.getVideo();
            long bytes = v.getFileSize() != null ? v.getFileSize() : 0L;
            attachments.add(new PendingAttachment(
                    v.getFileId(), v.getFileName(), v.getMimeType(), bytes,
                    MessageAttachment.KIND_FILE));
        }
        if (msg.hasVideoNote() && msg.getVideoNote() != null) {
            var vn = msg.getVideoNote();
            long bytes = vn.getFileSize() != null ? vn.getFileSize() : 0L;
            attachments.add(new PendingAttachment(
                    vn.getFileId(), null, null, bytes,
                    MessageAttachment.KIND_FILE));
        }
    }

    private static String pickInboundText(Message msg) {
        if (msg.hasText()) return msg.getText();
        if (msg.getCaption() != null) return msg.getCaption();
        return "";
    }

    /**
     * JCLAW-366: stage a STATIC (non-animated, non-video) sticker's WEBP as an
     * image attachment so the model can see the picture, reusing the same
     * {@code getFile} download path as photos. Animated (TGS) and video (WEBM)
     * stickers are NOT staged — they aren't a still image the vision path can
     * consume, and we deliberately don't convert them — the
     * {@link #stickerNote(Sticker)}
     * placeholder is the only surfacing for those. Telegram's WEBP is sniffed
     * to {@code image/webp} on disk by {@code finalizeAttachment}; the reported
     * MIME here is a best-effort hint.
     */
    private static void collectStickerAttachment(Message msg, List<PendingAttachment> attachments) {
        if (!msg.hasSticker() || msg.getSticker() == null) return;
        var s = msg.getSticker();
        boolean animated = Boolean.TRUE.equals(s.getIsAnimated());
        boolean video = Boolean.TRUE.equals(s.getIsVideo());
        if (animated || video) return; // placeholder note only
        long bytes = s.getFileSize() != null ? s.getFileSize() : 0L;
        attachments.add(new PendingAttachment(
                s.getFileId(), null, "image/webp", bytes,
                MessageAttachment.KIND_IMAGE));
    }

    /**
     * JCLAW-366: build a text context note for the non-attachment "rich" inbound
     * types this story surfaces — sticker, location, venue. Returns "" when none
     * are present. A sticker yields {@code [sticker: 😀 (set X)]}; a venue yields
     * its title/address; a bare location yields its lat/long. Only one of these
     * is ever present on a given Message, but they're checked independently so a
     * future combined shape still degrades gracefully.
     */
    private static String inboundContextNote(Message msg) {
        var parts = new ArrayList<String>(1);
        if (msg.hasSticker() && msg.getSticker() != null) {
            parts.add(stickerNote(msg.getSticker()));
        }
        // Venue wraps a location, so prefer the richer venue note and skip the
        // bare-location branch when a venue is present.
        if (msg.getVenue() != null) {
            parts.add(venueNote(msg.getVenue()));
        } else if (msg.hasLocation() && msg.getLocation() != null) {
            parts.add(locationNote(msg.getLocation()));
        }
        return String.join("\n", parts);
    }

    /**
     * {@code [sticker: <emoji> (set <name>)]} — emoji and set name are both
     * optional on the Bot API object, so each is omitted when absent. A sticker
     * with neither degrades to a bare {@code [sticker]}.
     */
    private static String stickerNote(Sticker s) {
        var sb = new StringBuilder("[sticker");
        boolean hasEmoji = s.getEmoji() != null && !s.getEmoji().isBlank();
        if (hasEmoji) sb.append(": ").append(s.getEmoji().strip());
        if (s.getSetName() != null && !s.getSetName().isBlank()) {
            sb.append(hasEmoji ? " " : ": ").append("(set ").append(s.getSetName().strip()).append(')');
        }
        return sb.append(']').toString();
    }

    /** {@code [location: <lat>, <long>]} from the location's coordinates. */
    private static String locationNote(Location loc) {
        return "[location: %s, %s]".formatted(loc.getLatitude(), loc.getLongitude());
    }

    /**
     * {@code [venue: <title> — <address> (<lat>, <long>)]}. Title/address are
     * appended when present; the embedded location's coordinates ride in
     * parentheses when the venue carries a location (it always should).
     */
    private static String venueNote(Venue v) {
        var sb = new StringBuilder("[venue");
        if (v.getTitle() != null && !v.getTitle().isBlank()) sb.append(": ").append(v.getTitle().strip());
        if (v.getAddress() != null && !v.getAddress().isBlank()) sb.append(" — ").append(v.getAddress().strip());
        var loc = v.getLocation();
        if (loc != null) sb.append(" (%s, %s)".formatted(loc.getLatitude(), loc.getLongitude()));
        return sb.append(']').toString();
    }

    /**
     * JCLAW-366: the quoted block for a reply or native quote, or null when {@code msg} is neither.
     * A native quote carries only the span the user selected; otherwise the replied-to text, or its
     * media type when it has none. JCLAW-1296: the block names who wrote the replied-to message.
     */
    private static @Nullable String buildReplyContext(Message msg, @Nullable Long botUserId) {
        var quote = msg.getQuote();
        if (quote != null && quote.getText() != null && !quote.getText().isBlank()) {
            return QuotedReply.block(replySource(msg, botUserId), quote.getText(), true);
        }
        var replyTo = msg.getReplyToMessage();
        if (replyTo == null) return null;
        String body = replyToText(replyTo);
        if (body.isEmpty()) {
            String media = replyToMediaType(replyTo);
            if (media == null) return null;
            body = "[" + media + "]";
        }
        return QuotedReply.block(replySource(msg, botUserId), body, false);
    }

    /** Completes "Replying to …" with the replied-to message's author, as far as Telegram names it. */
    private static String replySource(Message msg, @Nullable Long botUserId) {
        var replyTo = msg.getReplyToMessage();
        if (replyTo == null) return "an earlier message";
        if (isReplyToBot(msg, botUserId)) {
            return replyToText(replyTo).startsWith(ReminderDispatcher.TELEGRAM_FRAMING)
                    ? "a reminder this bot sent" : "an earlier message from this bot";
        }
        var name = replyTo.getFrom() != null ? displayNameOf(replyTo.getFrom()) : null;
        return name != null ? "a message from " + name : "an earlier message";
    }

    /** Text/caption of the replied-to message, trimmed; "" when it carries neither. */
    private static String replyToText(Message replyTo) {
        if (replyTo.hasText() && replyTo.getText() != null) return replyTo.getText().strip();
        if (replyTo.getCaption() != null && !replyTo.getCaption().isBlank()) return replyTo.getCaption().strip();
        return "";
    }

    /**
     * A short media-type label for a media-only replied-to message, or null when
     * it isn't one of the recognized media shapes. Used only when the replied-to
     * message has no text/caption of its own.
     */
    private static @Nullable String replyToMediaType(Message replyTo) {
        if (replyTo.hasPhoto()) return "photo";
        if (replyTo.hasSticker()) return "sticker";
        if (replyTo.hasVoice()) return "voice";
        if (replyTo.hasAudio()) return "audio";
        if (replyTo.hasVideo()) return "video";
        if (replyTo.hasVideoNote()) return "video note";
        if (replyTo.hasDocument()) return "document";
        if (replyTo.getVenue() != null) return "venue";
        if (replyTo.hasLocation()) return "location";
        return null;
    }

    /**
     * JCLAW-109: parse an SDK {@link Update} for an inline-keyboard
     * callback query. Returns null when the update isn't a callback,
     * when the callback has no data field (Telegram theoretically allows
     * games without data — we don't use that), or when identity fields
     * required for authorization are missing. Separate entry point from
     * {@link #parseUpdate(Update)} so callers can cleanly distinguish
     * "text message arrived" from "keyboard tap arrived."
     */
    public static @Nullable InboundCallback parseCallback(Update update) {
        if (update == null || update.getCallbackQuery() == null) return null;
        CallbackQuery cq = update.getCallbackQuery();
        if (cq.getData() == null || cq.getData().isBlank()) return null;
        if (cq.getFrom() == null) return null;

        String callbackId = cq.getId();
        String fromId = String.valueOf(cq.getFrom().getId());
        String chatId = null;
        String chatType = null;
        Integer messageId = null;
        var origin = cq.getMessage();
        if (origin != null) {
            messageId = origin.getMessageId();
            if (origin instanceof Message mm) {
                chatId = mm.getChatId() != null ? String.valueOf(mm.getChatId()) : null;
                chatType = mm.getChat() != null ? mm.getChat().getType() : null;
            }
        }
        return new InboundCallback(callbackId, chatId, chatType, fromId, messageId, cq.getData());
    }

    /** Parse a Gson {@link JsonObject} update (webhook payload) into an {@link InboundCallback}. */
    public static @Nullable InboundCallback parseCallback(JsonObject update) {
        try {
            Update sdk = JACKSON.readValue(update.toString(), Update.class);
            return parseCallback(sdk);
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, CHANNEL_NAME,
                    "Callback parse error: %s".formatted(e.getMessage()));
            return null;
        }
    }
}
