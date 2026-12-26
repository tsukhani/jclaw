package channels;

import org.jspecify.annotations.Nullable;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import services.EventLogger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Generic Telegram approve/deny button workflow (JCLAW-373).
 *
 * <p>The {@code /model} selector (JCLAW-109) proved out the inline-keyboard
 * + {@code callback_query} plumbing, but only that one feature used it.
 * This service generalizes it so any code path — a dangerous tool, an
 * {@code exec} call, a privileged slash command — can surface an
 * interactive approve/deny prompt to the bound user and block until they
 * tap a button (or it times out).
 *
 * <h2>Lifecycle</h2>
 * <ol>
 *   <li>The requesting code calls {@link #request} with the chat to prompt,
 *       the bound user's Telegram id (for gating), and a human-readable
 *       prompt, in as many messages as it needs. The service sends them in
 *       order, renders approve/deny buttons on the last via
 *       {@link TelegramChannel#sendMessageWithKeyboard} and registers a
 *       pending entry keyed by a fresh approval id.</li>
 *   <li>The user taps a button. {@link TelegramCallbackDispatcher} parses
 *       the {@code a:}-prefixed callback and calls {@link #resolve}, which
 *       gates on the bound user id and completes the pending future.</li>
 *   <li>The requesting code observes the {@link Outcome} on the returned
 *       future (or via the blocking {@link #await} helper) and proceeds or
 *       aborts.</li>
 * </ol>
 *
 * <p>The shared approve/deny lifecycle (pending registry, resolve, expiry,
 * await) lives in {@link ApprovalRegistry}; this class supplies only the
 * Telegram-specific emit (inline keyboard), the {@code Decision}→{@code Outcome}
 * mapping, and how the live prompt is retired.
 */
public final class TelegramApprovalService {

    private TelegramApprovalService() {}

    private static final String LOG_CATEGORY = "channel";
    private static final String CHANNEL_NAME = "telegram";

    /** How a resolved approval was decided. */
    public enum Outcome { APPROVED_ONCE, APPROVED_SESSION, APPROVED_ALWAYS, DENIED, TIMED_OUT, EXPIRED }

    private static final ApprovalRegistry<TelegramApprovalCallback.Decision, Outcome> REGISTRY =
            new ApprovalRegistry<>(CHANNEL_NAME, TelegramApprovalService::toOutcome, o -> o == Outcome.DENIED);

    /** Bot API sendMessage text: "1-4096 characters after entities parsing". From the docs, not measured by a send. */
    public static final int MESSAGE_MAX_CHARS = 4096;

    private static final String CONFIRMED = "\n\n✓ Confirmed.";
    private static final String DECLINED = "\n\n✕ Declined.";
    private static final String UNANSWERED = "\n\n⏲ No answer in time.";

    /** The most a {@link #confirm} question's HTML may be, so the answer line added on resolve or expiry still fits. */
    public static final int CONFIRMATION_MAX_CHARS = MESSAGE_MAX_CHARS
            - Math.max(CONFIRMED.length(), Math.max(DECLINED.length(), UNANSWERED.length()));

    /**
     * Request an interactive approval. Sends {@code parts} to the given chat in order, with the approve/deny
     * buttons on the last, and returns a future that completes when the bound user taps a button (via
     * {@link #resolve}) or {@link #expire} is called. The buttons only ever follow the whole prompt (JF-294): when a
     * part is over {@link #MESSAGE_MAX_CHARS} nothing is sent, and when a part fails to send the rest is not sent,
     * so there is nothing to tap. No other prompt's messages reach the chat between this prompt's first part and its
     * buttons ({@link ApprovalRegistry#sending}), a one-message prompt's included.
     *
     * @param botToken         bot to send through
     * @param chatId           chat to prompt (the bound user's private chat)
     * @param authorizedUserId Telegram user id allowed to resolve this
     *                         approval; a tap from any other user is rejected
     * @param parts            HTML-safe prompt text describing what is being approved (e.g. the tool name and
     *                         arguments), one entry a message
     * @param allowScopes      when {@code true}, render session/always
     *                         buttons in addition to once; when {@code false}
     *                         render only a single Approve button
     * @return a future for the {@link Outcome}, already {@link Outcome#EXPIRED} when the prompt was not sent whole
     */
    public static CompletableFuture<Outcome> request(String botToken, String chatId,
                                                     String authorizedUserId, List<String> parts,
                                                     boolean allowScopes) {
        return REGISTRY.sending(botToken + "\n" + chatId,
                () -> send(botToken, chatId, authorizedUserId, parts, allowScopes));
    }

    private static CompletableFuture<Outcome> send(String botToken, String chatId,
                                                   String authorizedUserId, List<String> parts,
                                                   boolean allowScopes) {
        var future = new CompletableFuture<Outcome>();
        if (parts.isEmpty() || parts.stream().anyMatch(part -> part.length() > MESSAGE_MAX_CHARS)) {
            EventLogger.warn(LOG_CATEGORY, null, CHANNEL_NAME,
                    ("Approval prompt for chat %s has no part, or a part over %d characters; nothing sent, "
                            + "resolving as EXPIRED")
                            .formatted(chatId, MESSAGE_MAX_CHARS));
            future.complete(Outcome.EXPIRED);
            return future;
        }
        var channel = TelegramChannel.forToken(botToken);
        int last = parts.size() - 1;
        var earlier = new ArrayList<String>();
        for (int i = 0; i < last; i++) {
            var sent = channel.trySend(chatId, parts.get(i));
            earlier.addAll(sent.messageIds());
            if (!sent.ok()) {
                EventLogger.warn(LOG_CATEGORY, null, CHANNEL_NAME,
                        "Approval prompt part %d of %d failed to send to chat %s; no buttons shown, resolving as EXPIRED"
                                .formatted(i + 1, parts.size(), chatId));
                future.complete(Outcome.EXPIRED);
                return future;
            }
        }
        var approvalId = ApprovalRegistry.newId();
        var keyboard = keyboard(approvalId, allowScopes);
        if (askWithButtons(botToken, chatId, approvalId, authorizedUserId, future, "⏲ Approval request expired.",
                ApprovalRegistry.Answers.APPROVAL, List.copyOf(earlier),
                () -> channel.sendMessageWithKeyboard(chatId, parts.get(last), keyboard))) {
            EventLogger.info(LOG_CATEGORY, null, CHANNEL_NAME,
                    "Approval %s requested in chat %s".formatted(approvalId, chatId));
        } else {
            EventLogger.warn(LOG_CATEGORY, null, CHANNEL_NAME,
                    "Approval prompt failed to send to chat %s; resolving as EXPIRED".formatted(chatId));
        }
        return future;
    }

    /**
     * Registers {@code future} as {@code approvalId}'s answer, which only {@code userId}'s tap gives, then sends the
     * message with its buttons through {@code send}, which returns the message's id or null when it did not send. The
     * entry is pending before the send (JF-1402): the user can tap the buttons as soon as Telegram delivers them, before
     * the send returns here. A send that fails expires the entry, so {@code future} completes as
     * {@link Outcome#EXPIRED} and a later tap finds nothing pending. An entry that expires once sent has its message
     * edited to {@code expired}; the callback dispatcher deletes or edits a tapped one.
     *
     * @param earlier the ids of the messages the prompt took before this one
     * @return whether the message was sent
     */
    // S107: the prompt's chat and id, who answers it, how it ends, and how it is sent. S4276: an IntSupplier could not
    // return the null of a message that was not sent.
    @SuppressWarnings({"java:S107", "java:S4276"})
    private static boolean askWithButtons(String botToken, String chatId, String approvalId, String userId,
                                          CompletableFuture<Outcome> future, String expired,
                                          ApprovalRegistry.Answers answers, List<String> earlier,
                                          Supplier<@Nullable Integer> send) {
        var sentId = new AtomicReference<@Nullable Integer>();
        REGISTRY.register(approvalId, userId, future, new ApprovalRegistry.LivePrompt() {
            @Override public void onResolved(boolean denied) {
                // The callback dispatcher retires the tapped message, once it has acknowledged the tap.
            }
            @Override public void onExpired() {
                var messageId = sentId.get();
                if (messageId != null) TelegramChannel.editMessageText(botToken, chatId, messageId, expired, null);
            }
            @Override public List<String> earlierMessageIds() {
                return earlier;
            }
        }, answers);
        var messageId = send.get();
        if (messageId == null) {
            REGISTRY.expire(approvalId, Outcome.EXPIRED);
            return false;
        }
        sentId.set(messageId);
        return true;
    }

    /**
     * Ask {@code askerId} a yes/no question in {@code chatId} and its forum topic {@code threadId} (JF-1398): one
     * message, {@code html}, with Yes and No buttons that only the asker's tap resolves, through the same registry and
     * callbacks as an approval. The tapped message is deleted in a private chat, and elsewhere keeps the question and
     * adds the answer; one that expires says no one answered. Resolves as {@link Outcome#EXPIRED} at once when {@code html} is over
     * {@link #CONFIRMATION_MAX_CHARS} or the message did not send.
     *
     * @param threadId the forum topic to ask in, or null outside one
     */
    public static CompletableFuture<Outcome> confirm(String botToken, String chatId, @Nullable Integer threadId,
                                                     String askerId, String html) {
        return REGISTRY.sending(botToken + "\n" + chatId,
                () -> sendConfirmation(botToken, chatId, threadId, askerId, html));
    }

    private static CompletableFuture<Outcome> sendConfirmation(String botToken, String chatId,
                                                               @Nullable Integer threadId, String askerId,
                                                               String html) {
        var future = new CompletableFuture<Outcome>();
        if (html.isBlank() || html.length() > CONFIRMATION_MAX_CHARS) {
            EventLogger.warn(LOG_CATEGORY, null, CHANNEL_NAME,
                    "Confirmation for chat %s is blank or over %d characters; nothing sent, resolving as EXPIRED"
                            .formatted(chatId, CONFIRMATION_MAX_CHARS));
            future.complete(Outcome.EXPIRED);
            return future;
        }
        var approvalId = ApprovalRegistry.newId();
        var keyboard = confirmationKeyboard(approvalId);
        if (askWithButtons(botToken, chatId, approvalId, askerId, future, html + UNANSWERED,
                new ApprovalRegistry.Answers("Confirmed.", html + CONFIRMED, "Declined.", html + DECLINED), List.of(),
                () -> TelegramChannel.forToken(botToken).sendMessageWithKeyboard(chatId, html, keyboard, null, threadId))) {
            EventLogger.info(LOG_CATEGORY, null, CHANNEL_NAME,
                    "Confirmation %s asked of user %s in chat %s".formatted(approvalId, askerId, chatId));
        } else {
            EventLogger.warn(LOG_CATEGORY, null, CHANNEL_NAME,
                    "Confirmation failed to send to chat %s; resolving as EXPIRED".formatted(chatId));
        }
        return future;
    }

    /**
     * Withdraw the prompt {@code future} answers, as a stopped turn does: it reads as unanswered, a later tap finds it
     * no longer pending, and {@code future} completes as {@link Outcome#EXPIRED}. Nothing once it was answered.
     */
    public static void withdraw(CompletableFuture<Outcome> future) {
        REGISTRY.expire(future, Outcome.EXPIRED);
    }

    /**
     * Block the calling (virtual) thread until the approval resolves or the
     * timeout elapses. On timeout the pending entry is dropped and the
     * keyboard is cleared so the stale prompt can't be tapped afterwards.
     *
     * @return the {@link Outcome}; {@link Outcome#TIMED_OUT} if no tap
     *         arrived within {@code timeout}
     */
    public static Outcome await(CompletableFuture<Outcome> future, Duration timeout) {
        return REGISTRY.await(future, timeout, Outcome.TIMED_OUT);
    }

    /**
     * Resolve a pending approval from a callback tap. Gates on the bound
     * user id (mirrors the {@code /model} callback gating): a tap from a
     * user the approval wasn't issued for is rejected without resolving.
     *
     * @param approvalId id from the parsed callback payload
     * @param decision   the tapped decision
     * @param fromId     Telegram user id of the tapper (callback {@code fromId})
     * @return a {@link Resolution} describing what happened — the dispatcher
     *         uses it to answer the callback query appropriately
     */
    public static Resolution resolve(String approvalId, TelegramApprovalCallback.Decision decision, String fromId) {
        var r = REGISTRY.resolve(approvalId, decision, fromId);
        return new Resolution(r.resolved(), r.outcome(), r.userMessage(), r.messageText(), r.earlierMessageIds());
    }

    /**
     * Expire a pending approval without a user decision (timeout or
     * shutdown). Completes the future with {@code outcome} and removes the
     * entry. No-op if already resolved.
     */
    public static void expire(String approvalId, Outcome outcome) {
        REGISTRY.expire(approvalId, outcome);
    }

    /** Visible only for testing: whether an approval id is still pending. */
    public static boolean isPending(String approvalId) {
        return REGISTRY.isPending(approvalId);
    }

    /** Visible only for testing: drop every pending entry. */
    public static void clearAll() {
        REGISTRY.clearAll();
    }

    /**
     * Visible only for testing: register a pending entry without the live
     * Telegram I/O that {@link #request} performs. Exercises the
     * resolve/expire/gating logic against an in-memory future.
     */
    public static CompletableFuture<Outcome> registerForTest(String approvalId, String authorizedUserId) {
        return REGISTRY.registerForTest(approvalId, authorizedUserId);
    }

    // ── Internals ──────────────────────────────────────────────────────

    private static Outcome toOutcome(TelegramApprovalCallback.Decision decision) {
        return switch (decision) {
            case APPROVE_ONCE -> Outcome.APPROVED_ONCE;
            case APPROVE_SESSION -> Outcome.APPROVED_SESSION;
            case APPROVE_ALWAYS -> Outcome.APPROVED_ALWAYS;
            case DENY -> Outcome.DENIED;
        };
    }

    /** A confirmation's Yes and No, on the approval callbacks' once and deny ({@link TelegramApprovalCallback}). */
    static InlineKeyboardMarkup confirmationKeyboard(String approvalId) {
        var row = new InlineKeyboardRow(List.of(
                InlineKeyboardButton.builder()
                        .text("✓ Yes")
                        .callbackData(TelegramApprovalCallback.encodeApproveOnce(approvalId))
                        .build(),
                InlineKeyboardButton.builder()
                        .text("✕ No")
                        .callbackData(TelegramApprovalCallback.encodeDeny(approvalId))
                        .build()));
        return InlineKeyboardMarkup.builder().keyboardRow(row).build();
    }

    /**
     * Build the approve/deny keyboard. With {@code allowScopes}, the approve
     * options fan out to Once / Session / Always on their own row; the Deny
     * button always sits on the final row.
     */
    static InlineKeyboardMarkup keyboard(String approvalId, boolean allowScopes) {
        if (allowScopes) {
            var approveRow = new InlineKeyboardRow(List.of(
                    InlineKeyboardButton.builder()
                            .text("✓ Once")
                            .callbackData(TelegramApprovalCallback.encodeApproveOnce(approvalId))
                            .build(),
                    InlineKeyboardButton.builder()
                            .text("✓ Session")
                            .callbackData(TelegramApprovalCallback.encodeApproveSession(approvalId))
                            .build(),
                    InlineKeyboardButton.builder()
                            .text("✓ Always")
                            .callbackData(TelegramApprovalCallback.encodeApproveAlways(approvalId))
                            .build()));
            var denyRow = new InlineKeyboardRow(InlineKeyboardButton.builder()
                    .text("✕ Deny")
                    .callbackData(TelegramApprovalCallback.encodeDeny(approvalId))
                    .build());
            return InlineKeyboardMarkup.builder().keyboardRow(approveRow).keyboardRow(denyRow).build();
        }
        var row = new InlineKeyboardRow(List.of(
                InlineKeyboardButton.builder()
                        .text("✓ Approve")
                        .callbackData(TelegramApprovalCallback.encodeApproveOnce(approvalId))
                        .build(),
                InlineKeyboardButton.builder()
                        .text("✕ Deny")
                        .callbackData(TelegramApprovalCallback.encodeDeny(approvalId))
                        .build()));
        return InlineKeyboardMarkup.builder().keyboardRow(row).build();
    }

    /**
     * Result of {@link #resolve}, consumed by the dispatcher to answer the
     * callback query.
     *
     * @param resolved   whether the pending future was completed by this tap
     * @param outcome    the resolved outcome when {@code resolved}; empty
     *                   otherwise
     * @param userMessage short message for {@code answerCallbackQuery}
     * @param messageText what the tapped message becomes when {@code resolved}, unless it is deleted
     * @param earlierMessageIds the ids of the messages the prompt took before the tapped one
     */
    public record Resolution(boolean resolved, Optional<Outcome> outcome, String userMessage, String messageText,
                             List<String> earlierMessageIds) {}
}
