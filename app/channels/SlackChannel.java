package channels;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.slack.api.Slack;
import com.slack.api.SlackConfig;
import com.slack.api.app_backend.SlackSignature;
import com.slack.api.methods.MethodsClient;
import com.slack.api.methods.SlackApiException;
import com.slack.api.methods.request.chat.ChatPostMessageRequest;
import com.slack.api.model.event.MessageEvent;
import com.slack.api.util.http.SlackHttpClient;
import com.slack.api.util.json.GsonFactory;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.EventLogger;
import utils.HttpFactories;
import utils.RetryScheduler;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

/**
 * Slack Web API + Events API client, on the official Slack SDK (com.slack.api).
 *
 * <p>JCLAW-83: inbound uses {@link SlackSignature.Verifier} + the typed
 * {@link MessageEvent} model; outbound uses the Web API {@code MethodsClient}.
 * The SDK manages its own OkHttp client, so Slack traffic stays off JClaw's
 * LLM/general connection pools.
 *
 * <p>JCLAW-441: outbound is per-agent-binding. The send/stream methods take an
 * explicit bot token (resolved from the agent's {@link models.SlackBinding} at
 * the call site); {@link #forToken(String)} binds an instance to one agent's bot
 * for the generic {@link Channel} send path ({@code ChannelRegistry}). There
 * is no app-global Slack config.
 */
public class SlackChannel implements Channel {

    /** Shared SDK entry point; {@code methods(token)} yields a per-token client. */
    private static final Slack slack = Slack.getInstance();
    /** bot token → the SDK instance {@link #installForTest} pointed at a stand-in Web API; empty outside a test. */
    private static final Map<String, Slack> STAND_INS_FOR_TEST = new ConcurrentHashMap<>();
    /** bot token → what {@link #installFileDownloadsForTest} answers its file downloads with; empty outside a test. */
    private static final Map<String, Function<Request, Response>> FILE_DOWNLOAD_STAND_INS_FOR_TEST =
            new ConcurrentHashMap<>();
    /** bot token → what {@link #installFileUploadsForTest} answers its file uploads' bytes with; empty outside a test. */
    private static final Map<String, Function<Request, Response>> FILE_UPLOAD_STAND_INS_FOR_TEST =
            new ConcurrentHashMap<>();
    /** Every refusal {@link #refuseInTestMode} made, until {@link #drainRefusalsForTest} takes it. */
    private static final Queue<TestModeRefusal> REFUSALS_FOR_TEST = new ConcurrentLinkedQueue<>();
    /** Slack's snake_case Gson for deserializing inbound event POJOs. */
    private static final Gson SLACK_GSON = GsonFactory.createSnakeCase();

    private static final String CHANNEL_NAME = "slack";
    private static final String CHANNEL = "channel";
    private static final String FILES_KEY = "files";
    /** Slack's rate-limit error code, returned by chat.postMessage on 429. */
    private static final String ERR_RATELIMITED = "ratelimited";

    /** This instance's per-agent bot token (JCLAW-441), or null for instances
     *  used only for inbound/metadata ({@link #channelName}, file-send no-ops).
     *  The generic {@link Channel} send path requires it. */
    private final @Nullable String botToken;

    /** Optional Slack {@code thread_ts} this instance replies into (JCLAW-83);
     *  null = post at channel level. */
    private final @Nullable String outboundThreadTs;

    public SlackChannel() { this(null, null); }

    private SlackChannel(@Nullable String botToken, @Nullable String outboundThreadTs) {
        this.botToken = botToken;
        this.outboundThreadTs = outboundThreadTs;
    }

    /** JCLAW-441: an instance bound to one agent's bot token, for the generic
     *  {@link Channel} send path. Slack's SDK client is per-token + stateless, so
     *  no caching is needed (unlike Telegram's {@code forToken}). */
    public static SlackChannel forToken(String botToken) {
        return new SlackChannel(botToken, null);
    }

    /**
     * Test-only: every Web API call made with {@code botToken}, by this class, {@link SlackWebApi} or
     * {@link SlackFileUploader}, goes to {@code methodsUrlPrefix}, as {@code http://127.0.0.1:<port>/api/}, in place
     * of Slack, from any thread, as {@code TelegramChannel.installForTest} does for the Bot API.
     * {@link #clearForTest} undoes it.
     */
    public static void installForTest(String botToken, String methodsUrlPrefix) {
        var config = new SlackConfig();
        config.setMethodsEndpointUrlPrefix(methodsUrlPrefix);
        STAND_INS_FOR_TEST.put(botToken, Slack.getInstance(config));
    }

    /**
     * Test-only: every file download {@link SlackFileDownloader} makes with {@code botToken}, a redirect's included, is
     * answered by {@code files} in place of Slack, from any thread, once the download's own URL and host checks pass, and
     * opens no socket. {@link #clearForTest} undoes it.
     */
    public static void installFileDownloadsForTest(String botToken, Function<Request, Response> files) {
        FILE_DOWNLOAD_STAND_INS_FOR_TEST.put(botToken, files);
    }

    /**
     * Test-only: every file's bytes {@link SlackFileUploader} sends to its presigned upload URL with {@code botToken}
     * are answered by {@code uploads} in place of Slack, from any thread, once the uploader's host check passes, and
     * open no socket. {@link #clearForTest} undoes it.
     */
    public static void installFileUploadsForTest(String botToken, Function<Request, Response> uploads) {
        FILE_UPLOAD_STAND_INS_FOR_TEST.put(botToken, uploads);
    }

    /**
     * Test-only: undo {@link #installForTest}, {@link #installFileDownloadsForTest} and
     * {@link #installFileUploadsForTest}.
     */
    public static void clearForTest(String botToken) throws Exception {
        FILE_DOWNLOAD_STAND_INS_FOR_TEST.remove(botToken);
        FILE_UPLOAD_STAND_INS_FOR_TEST.remove(botToken);
        var standIn = STAND_INS_FOR_TEST.remove(botToken);
        if (standIn != null) standIn.close();
    }

    /**
     * The Web API client every Slack call made with {@code botToken} goes through: its stand-in's, if a test installed
     * one, else {@link #sdk}'s.
     */
    static MethodsClient methods(@Nullable String botToken) {
        return sdk(botToken).methods(botToken);
    }

    /** The SDK a call made with {@code token} goes through, a bot's or, for a Socket Mode connection, an app's. */
    static Slack sdk(@Nullable String token) {
        var standIn = token == null ? null : STAND_INS_FOR_TEST.get(token);
        return standIn != null ? standIn : sdk();
    }

    /**
     * The SDK of every token no test installed a stand-in for. In test mode it is
     * {@link RefusedInTestMode}'s, so a test that forgot {@link #installForTest} reaches no Slack server, as made-up
     * tokens did on every run, logging Slack's {@code invalid_auth} (JF-1456).
     */
    private static Slack sdk() {
        return Play.runningInTestMode() ? RefusedInTestMode.SLACK : slack;
    }

    /**
     * The client a file download made with {@code botToken} goes through: {@code production} itself outside test mode.
     * In test mode it is {@code production} answered by the token's {@link #installFileDownloadsForTest} stand-in, or
     * refusing each request before it leaves the JVM, as {@link #sdk} refuses a Web API call: the download fetches
     * {@code url_private} on a client of its own, which the SDK's refusal never reaches (JF-1458).
     */
    static OkHttpClient fileDownloads(String botToken, OkHttpClient production) {
        return answeredInTestMode(production, FILE_DOWNLOAD_STAND_INS_FOR_TEST.get(botToken), "file download from",
                "installFileDownloadsForTest");
    }

    /**
     * The client a file's bytes uploaded with {@code botToken} go through, to the presigned URL
     * {@code files.getUploadURLExternal} returned: {@code production} itself outside test mode, and in test mode
     * answered by the token's {@link #installFileUploadsForTest} stand-in or refused, as {@link #fileDownloads} is.
     * The two Web API calls around it go through {@link #methods}, but the bytes go on a client of the uploader's own
     * (JF-1459).
     */
    static OkHttpClient fileUploads(String botToken, OkHttpClient production) {
        return answeredInTestMode(production, FILE_UPLOAD_STAND_INS_FOR_TEST.get(botToken), "file upload to",
                "installFileUploadsForTest");
    }

    private static OkHttpClient answeredInTestMode(OkHttpClient production,
                                                   @Nullable Function<Request, Response> standIn,
                                                   String call, String seam) {
        if (!Play.runningInTestMode()) return production;
        Interceptor answer = standIn != null
                ? chain -> standIn.apply(chain.request())
                : chain -> {
                    throw refuseInTestMode(call + " " + chain.request().url().host(),
                            "no stand-in for its token (SlackChannel." + seam + ")");
                };
        return production.newBuilder().addInterceptor(answer).build();
    }

    /** A Slack call refused in test mode, and the thread that made it. */
    public record TestModeRefusal(String message, String thread) {}

    /**
     * Refuses a Slack call made in test mode with no stand-in: logs the refusal as an error and keeps it, so the
     * suite's {@code SlackRefusalGuard} fails the test that made it unless the test declares it expects one
     * (JF-1457). Every such refusal goes through here, so none is only a log line. Returns the exception the call
     * fails with.
     */
    static IOException refuseInTestMode(String call, String reason) {
        var refusal = "Slack's %s refused in test mode: %s".formatted(call, reason);
        EventLogger.error(CHANNEL, null, CHANNEL_NAME, refusal);
        REFUSALS_FOR_TEST.add(new TestModeRefusal(refusal, Thread.currentThread().getName()));
        return new IOException(refusal);
    }

    /** Test-only: the refusals {@link #refuseInTestMode} made since the last call, oldest first. */
    public static List<TestModeRefusal> drainRefusalsForTest() {
        var drained = new ArrayList<TestModeRefusal>();
        for (var refusal = REFUSALS_FOR_TEST.poll(); refusal != null; refusal = REFUSALS_FOR_TEST.poll()) {
            drained.add(refusal);
        }
        return drained;
    }

    /** Fails each call at once with an {@link IOException} naming the method, which it also logs as an error. */
    private static final class RefusedInTestMode {
        static final Slack SLACK = build();

        private static Slack build() {
            var config = new SlackConfig();
            // On, each new token would first ask auth.test for its team, and log that refusal a second time.
            config.setStatsEnabled(false);
            var refusing = HttpFactories.general().newBuilder().addInterceptor(chain -> {
                throw refuseInTestMode(chain.request().url().pathSegments().getLast(),
                        "no stand-in for its token (SlackChannel.installForTest)");
            }).build();
            return Slack.getInstance(config, new SlackHttpClient(refusing));
        }
    }

    @Override
    public String channelName() { return CHANNEL_NAME; }

    /** JCLAW-141: generic cross-channel text send (the {@link Channel} contract). */
    @Override
    public SendResult sendText(String peerId, String text) {
        return sendWithRetry(peerId, text) ? SendResult.OK : SendResult.FAILED;
    }

    /** JCLAW-141: no native Slack file-upload send today (JCLAW-345). */
    @Override
    public SendResult sendPhoto(String peerId, File file, String caption) {
        return SendResult.FAILED;
    }

    /** JCLAW-141: no native Slack file-upload send today (JCLAW-345). */
    @Override
    public SendResult sendDocument(String peerId, File file, String caption) {
        return SendResult.FAILED;
    }

    /**
     * JCLAW-441: send to {@code channelId} as the bot identified by {@code botToken},
     * optionally replying into {@code threadTs}. Agents emit CommonMark; convert to
     * Slack mrkdwn so it renders formatted.
     */
    public static boolean sendMessage(String channelId, String text, @Nullable String threadTs, String botToken) {
        return sendMrkdwn(channelId, SlackMarkdownFormatter.format(text), threadTs, botToken);
    }

    /** {@link #sendMessage} for text that is Slack mrkdwn already; made once more when Slack asks to wait. */
    public static boolean sendMrkdwn(String channelId, String mrkdwn, @Nullable String threadTs, String botToken) {
        if (botToken == null || botToken.isBlank()) {
            EventLogger.error(CHANNEL, null, CHANNEL_NAME, "Slack send: no bot token");
            return false;
        }
        return post(botToken, channelId, mrkdwn, threadTs).ok();
    }

    @Override
    public SendResult trySend(String peerId, String text) {
        if (botToken == null || botToken.isBlank()) return SendResult.FAILED;
        return trySend(botToken, peerId, text, outboundThreadTs);
    }

    /**
     * Pure, testable {@code chat.postMessage} request builder — sets
     * {@code mrkdwn:true} and the optional {@code thread_ts} (null omitted, so
     * the reply posts at channel level).
     */
    public static ChatPostMessageRequest postRequest(String channelId, String text, @Nullable String threadTs) {
        return ChatPostMessageRequest.builder()
                .channel(channelId)
                .text(text)
                .mrkdwn(true)
                .threadTs(threadTs)
                .build();
    }

    private static SendResult trySend(String botToken, String channelId, String text, @Nullable String threadTs) {
        var a = postOnce(botToken, channelId, text, threadTs);
        if (a.ok()) return SendResult.OK;
        if (ERR_RATELIMITED.equals(a.error())) return SendResult.rateLimited(a.retryAfterMs());
        return SendResult.FAILED;
    }

    /** A single {@code chat.postMessage} attempt, surfacing Slack's error code and any
     *  rate-limit hint (JCLAW-454) so both the {@link SendResult} path and the
     *  error-reporting delivery path can build on one wire call. Never throws. */
    private record PostAttempt(boolean ok, @Nullable String error, long retryAfterMs, @Nullable String ts) {
        PostAttempt(boolean ok, @Nullable String error, long retryAfterMs) {
            this(ok, error, retryAfterMs, null);
        }
    }

    private static PostAttempt postOnce(String botToken, String channelId, String text,
                                        @Nullable String threadTs) {
        try {
            var resp = methods(botToken)
                    .chatPostMessage(postRequest(channelId, text, threadTs));
            if (resp.isOk()) {
                EventLogger.info(CHANNEL, null, CHANNEL_NAME,
                        "Message sent to channel %s".formatted(channelId));
                return new PostAttempt(true, null, 0L, resp.getTs());
            }
            if (ERR_RATELIMITED.equals(resp.getError())) {
                EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "Rate-limited (API error)");
                return new PostAttempt(false, ERR_RATELIMITED, 0L);
            }
            EventLogger.warn(CHANNEL, null, CHANNEL_NAME,
                    "Slack API error: %s".formatted(resp.getError()));
            return new PostAttempt(false, resp.getError(), 0L);
        } catch (SlackApiException e) {
            var http = e.getResponse();
            if (http != null && http.code() == 429) {
                long retryAfterMs = parseRetryAfterMs(http.header("Retry-After"));
                EventLogger.warn(CHANNEL, null, CHANNEL_NAME,
                        "Rate-limited; Retry-After=%sms".formatted(retryAfterMs));
                return new PostAttempt(false, ERR_RATELIMITED, retryAfterMs);
            }
            EventLogger.warn(CHANNEL, null, CHANNEL_NAME,
                    "Slack API error: %s".formatted(e.getResponseBody()));
            return new PostAttempt(false, "api_error", 0L);
        } catch (IOException e) {
            EventLogger.warn(CHANNEL, null, CHANNEL_NAME,
                    "Send failed: %s".formatted(e.getMessage()));
            return new PostAttempt(false, "io_error", 0L);
        }
    }

    /**
     * JCLAW-454: outcome of a task-output delivery send, carrying Slack's error code
     * ({@code channel_not_found} / {@code not_in_channel} / …) so
     * {@link services.DeliveryDispatcher} can record the real cause on a
     * {@code TaskRun}'s {@code delivery_error} instead of a generic message.
     */
    public record DeliveryOutcome(boolean ok, @Nullable String error, @Nullable String channelId, @Nullable String ts) {
        public DeliveryOutcome(boolean ok, @Nullable String error) { this(ok, error, null, null); }
        public static DeliveryOutcome delivered() { return new DeliveryOutcome(true, null); }
        /** JCLAW-1295: where the post landed, so a thread reply under it can be matched. */
        public static DeliveryOutcome delivered(String channelId, @Nullable String ts) {
            return new DeliveryOutcome(true, null, channelId, ts);
        }
        public static DeliveryOutcome failed(@Nullable String error) { return new DeliveryOutcome(false, error); }
    }

    /** Test seam (JCLAW-454): the resolve+post delivery primitive, swappable so unit tests
     *  exercise delivery dispatch without the Slack network — mirrors {@link SlackFileUploader}'s
     *  injectable {@code Uploader}. */
    @FunctionalInterface
    public interface DeliverySender {
        DeliveryOutcome send(String botToken, String target, String text);
    }

    static DeliverySender deliverySender = SlackChannel::sendForDeliveryLive;

    /**
     * JCLAW-454: resolve {@code target} (a channel id, {@code #name}, or bare name) to a
     * channel id and post {@code text} as the bot, returning Slack's error code on failure.
     * The single send path {@link services.DeliveryDispatcher} uses for task-output delivery.
     */
    public static DeliveryOutcome sendForDelivery(String botToken, String target, String text) {
        return deliverySender.send(botToken, target, text);
    }

    static DeliveryOutcome sendForDeliveryLive(String botToken, String target, String text) {
        if (botToken == null || botToken.isBlank()) return DeliveryOutcome.failed("missing_bot_token");
        // JCLAW-458: surface the real resolution failure (missing_scope vs channel_not_found) rather
        // than always reporting channel_not_found.
        var res = SlackWebApi.resolveChannel(botToken, target);
        if (res.channelId() == null) {
            return DeliveryOutcome.failed(res.error() != null ? res.error() : "channel_not_found");
        }
        String channelId = res.channelId();
        String body = SlackMarkdownFormatter.format(text);
        var sent = post(botToken, channelId, body, null);
        return sent.ok() ? DeliveryOutcome.delivered(channelId, sent.ts()) : DeliveryOutcome.failed(sent.error());
    }

    /**
     * {@link #postOnce}, made once more when Slack names a wait, off the VT carrier (JDK-8373224 safe).
     * channel_not_found / not_in_channel are not transient, so those are not made again.
     */
    private static PostAttempt post(String botToken, String channelId, String body, @Nullable String threadTs) {
        var a = postOnce(botToken, channelId, body, threadTs);
        if (a.ok() || a.retryAfterMs() <= 0) return a;
        try {
            // Untimed: a timed park is JDK-8373224, and a timeout here reported a slow retry that went on to succeed as a failure; the send's own HTTP timeouts bound the wait.
            return RetryScheduler.schedule(() -> postOnce(botToken, channelId, body, threadTs),
                    Math.min(a.retryAfterMs(), 60_000L)).get();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return new PostAttempt(false, "interrupted", 0L);
        } catch (ExecutionException _) {
            return a;
        }
    }

    /**
     * JCLAW-341/441: start a native Slack text stream in a thread as the bot
     * identified by {@code botToken}; return its {@code ts} (or null on failure).
     * {@code recipientUserId} is required for DM streaming. The {@code markdown_text}
     * fields render standard markdown natively (no mrkdwn conversion). Requires the
     * app to be a Slack AI Assistant with {@code assistant:write}.
     */
    public static @Nullable String startStream(String channelId, @Nullable String threadTs,
                                     @Nullable String recipientUserId, @Nullable String recipientTeamId,
                                     String initialMarkdown, String botToken) {
        if (botToken == null || botToken.isBlank()) return null;
        try {
            // A channel thread refuses the stream without the team: missing_recipient_team_id.
            var resp = methods(botToken).chatStartStream(r -> r
                    .channel(channelId).threadTs(threadTs).recipientUserId(recipientUserId)
                    .recipientTeamId(recipientTeamId).markdownText(initialMarkdown));
            if (resp.isOk()) return resp.getTs();
            EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "startStream not ok: %s".formatted(resp.getError()));
            return null;
        } catch (SlackApiException | IOException e) {
            EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "startStream failed: %s".formatted(e.getMessage()));
            return null;
        }
    }

    /** JCLAW-341/441: append a markdown delta to a live stream. Returns null once Slack took it, else Slack's error
     *  code, or why the call failed; the caller logs it, as a stream makes the call again and again. */
    public static @Nullable String appendStream(String channelId, String ts, String markdownDelta, String botToken) {
        if (botToken == null || botToken.isBlank()) return "missing_bot_token";
        try {
            var resp = methods(botToken)
                    .chatAppendStream(r -> r.channel(channelId).ts(ts).markdownText(markdownDelta));
            return resp.isOk() ? null : String.valueOf(resp.getError());
        } catch (SlackApiException | IOException e) {
            return String.valueOf(e.getMessage());
        }
    }

    /** JCLAW-341/441: finalize a live stream. Returns false on error. */
    public static boolean stopStream(String channelId, String ts, String botToken) {
        if (botToken == null || botToken.isBlank()) return false;
        try {
            var resp = methods(botToken).chatStopStream(r -> r.channel(channelId).ts(ts));
            if (!resp.isOk()) {
                EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "stopStream not ok: %s".formatted(resp.getError()));
            }
            return resp.isOk();
        } catch (SlackApiException | IOException _) {
            return false;
        }
    }

    /**
     * JCLAW-341/441: set (or clear, with {@code ""}) the assistant-thread status
     * line as the bot identified by {@code botToken}. Requires the AI Assistant
     * feature + {@code assistant:write} + a {@code thread_ts}. Best-effort.
     */
    public static void setAssistantStatus(String channelId, @Nullable String threadTs, String status,
                                          String botToken) {
        if (botToken == null || botToken.isBlank()) return;
        try {
            var resp = methods(botToken).assistantThreadsSetStatus(r -> r
                    .channelId(channelId).threadTs(threadTs).status(status));
            if (!resp.isOk()) {
                EventLogger.warn(CHANNEL, null, CHANNEL_NAME,
                        "setStatus(\"%s\") not ok: %s".formatted(status, resp.getError()));
            }
        } catch (SlackApiException | IOException e) {
            EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "setStatus failed: %s".formatted(e.getMessage()));
        }
    }

    /**
     * JCLAW-346: post {@code text} (mrkdwn) and return the new message's {@code ts}
     * (or null on failure). Used to seed the off-thread draft-preview message that
     * {@link #editMessage} then progressively edits. The text is posted verbatim —
     * the live preview shows raw deltas; the formatted text lands on the final edit.
     */
    public static @Nullable String postText(String channelId, String text, @Nullable String threadTs,
                                            String botToken) {
        if (botToken == null || botToken.isBlank()) return null;
        try {
            var resp = methods(botToken).chatPostMessage(postRequest(channelId, text, threadTs));
            if (!resp.isOk()) {
                EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "postText not ok: %s".formatted(resp.getError()));
                return null;
            }
            return resp.getTs();
        } catch (SlackApiException | IOException e) {
            EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "postText failed: %s".formatted(e.getMessage()));
            return null;
        }
    }

    /**
     * JCLAW-346: replace a message's text via {@code chat.update} (mrkdwn). Drives
     * the off-thread draft-preview edit loop + the final formatted edit. Returns
     * false on error so the caller can stop editing / fall back. (The chat.update
     * primitive is also the basis for JCLAW-347's edit action tool.)
     */
    public static boolean editMessage(String channelId, String ts, String text, String botToken) {
        if (botToken == null || botToken.isBlank()) return false;
        try {
            var resp = methods(botToken).chatUpdate(r -> r.channel(channelId).ts(ts).text(text));
            if (!resp.isOk()) {
                EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "editMessage not ok: %s".formatted(resp.getError()));
            }
            return resp.isOk();
        } catch (SlackApiException | IOException e) {
            EventLogger.warn(CHANNEL, null, CHANNEL_NAME, "editMessage failed: %s".formatted(e.getMessage()));
            return false;
        }
    }

    /**
     * JF-1401: delete a message the bot posted via {@code chat.delete}, which with a bot token deletes only that bot's
     * own messages (Slack's method reference). Returns false on error, so the caller can fall back to an edit.
     */
    public static boolean deleteMessage(String channelId, String ts, String botToken) {
        if (botToken == null || botToken.isBlank()) return false;
        try {
            return methods(botToken).chatDelete(r -> r.channel(channelId).ts(ts)).isOk();
        } catch (SlackApiException | IOException _) {
            return false;
        }
    }

    private static long parseRetryAfterMs(String header) {
        if (header == null || header.isBlank()) return 0L;
        try {
            return Long.parseLong(header.trim()) * 1000L;
        } catch (NumberFormatException _) {
            return 0L;
        }
    }

    // --- Inbound signature verification (SDK) ---

    /**
     * Verify a Slack request signature with the SDK's {@link SlackSignature.Verifier}:
     * HMAC-SHA256 over {@code v0:timestamp:body} plus a built-in 5-minute
     * stale-timestamp / replay window. JCLAW-441 passes the per-binding signing
     * secret here.
     */
    public static boolean verifySignature(String signingSecret, String timestamp, String body, String signature) {
        if (signingSecret == null || timestamp == null || signature == null) {
            return false;
        }
        return new SlackSignature.Verifier(new SlackSignature.Generator(signingSecret))
                .isValid(timestamp, body, signature);
    }

    // --- Inbound event parsing (SDK model) ---

    /** @param userName the sender's display name from the event's {@code user_profile}; null when Slack sent none */
    public record InboundMessage(String channelId, String userId, String text, @Nullable String threadTs,
                                 List<SlackPendingFile> files, String channelType,
                                 boolean botMentioned, @Nullable String userName) {}

    /**
     * Parse an Events API envelope into an {@link InboundMessage}, or null for
     * anything that isn't a plain user message. {@code botUserId} (the binding's
     * own bot, JCLAW-357) drops the bot's own messages in addition to the
     * {@code bot_id} guard. {@code url_verification} is handled by the controller.
     * The {@code file_share} subtype is admitted (it carries inbound files,
     * JCLAW-344); other subtypes (edits/joins/etc.) stay ignored pending
     * JCLAW-352/353.
     */
    public static @Nullable InboundMessage parseEvent(JsonObject payload, String botUserId) {
        if (!"event_callback".equals(str(payload, "type"))) {
            return null;
        }
        var eventObj = payload.getAsJsonObject("event");
        if (eventObj == null || !"message".equals(str(eventObj, "type"))) {
            return null;
        }
        if (eventObj.has("bot_id")) {
            return null;
        }
        var subtype = str(eventObj, "subtype");
        if (!subtype.isBlank() && !"file_share".equals(subtype)) {
            return null;
        }
        var user = str(eventObj, "user");
        if (botUserId != null && !botUserId.isBlank() && botUserId.equals(user)) {
            return null;
        }
        MessageEvent event;
        try {
            event = SLACK_GSON.fromJson(eventObj, MessageEvent.class);
        } catch (JsonParseException | IllegalStateException _) {
            // A structurally malformed event (e.g. a files field that isn't an
            // array) would otherwise throw inside Gson's typed mapping and
            // crash the webhook handler — Slack retries erroring endpoints and
            // eventually disables them. Not a plain user message → null.
            return null;
        }
        var text = event.getText() != null ? event.getText() : "";
        // JCLAW-354: channel_type ("im"/"channel"/"group"/"mpim") drives the access
        // gate (owner-only DM vs mention-gated channel); botMentioned is true when the
        // text carries a <@BOTID> mention (Slack renders mentions as <@U…> / <@U…|name>,
        // so a prefix match covers both forms).
        var channelType = str(eventObj, "channel_type");
        var botMentioned = botUserId != null && !botUserId.isBlank()
                && text.contains("<@" + botUserId);
        return new InboundMessage(
                event.getChannel(),
                event.getUser(),
                text,
                event.getThreadTs(),
                parseFiles(eventObj),
                channelType,
                botMentioned,
                profileName(eventObj));
    }

    /**
     * The sender's name from the event's {@code user_profile}, its display name before its real name. Slack's message
     * event schema and the SDK's {@code MessageEvent} leave the object out, so a payload without it names no one.
     */
    private static @Nullable String profileName(JsonObject eventObj) {
        if (!eventObj.has("user_profile") || !eventObj.get("user_profile").isJsonObject()) return null;
        var profile = eventObj.getAsJsonObject("user_profile");
        for (var key : List.of("display_name", "real_name")) {
            if (profile.has(key) && profile.get(key).isJsonPrimitive()) {
                var name = profile.get(key).getAsString().strip();
                if (!name.isEmpty()) return name;
            }
        }
        return null;
    }

    /** Extract the event's {@code files[]} array into pending downloads (JCLAW-344).
     *  Empty when absent — the text-only path. Prefers {@code url_private_download}
     *  (direct bytes) over {@code url_private} (which serves an HTML page). */
    private static List<SlackPendingFile> parseFiles(JsonObject eventObj) {
        if (!eventObj.has(FILES_KEY) || !eventObj.get(FILES_KEY).isJsonArray()) {
            return List.of();
        }
        var arr = eventObj.getAsJsonArray(FILES_KEY);
        var out = new ArrayList<SlackPendingFile>(arr.size());
        for (var el : arr) {
            if (!el.isJsonObject()) {
                continue;
            }
            var f = el.getAsJsonObject();
            var url = str(f, "url_private_download");
            if (url.isBlank()) {
                url = str(f, "url_private");
            }
            if (url.isBlank()) {
                continue; // nothing downloadable on this file object
            }
            long size = f.has("size") && !f.get("size").isJsonNull() ? f.get("size").getAsLong() : 0L;
            out.add(new SlackPendingFile(
                    str(f, "id"), url, str(f, "name"), str(f, "mimetype"), size, str(f, "subtype")));
        }
        return out;
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }
}
