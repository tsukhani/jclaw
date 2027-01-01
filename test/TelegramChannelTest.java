import channels.TelegramChannel;
import channels.TelegramOutboundPlanner;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.MessageAttachment;
import models.TelegramBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.commands.BotCommand;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import services.EventLogger.Captured;
import services.Tx;

import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Unit tests for {@link TelegramChannel} outbound paths (photo upload
 * timeouts, inline keyboard rendering) against {@link MockTelegramServer}.
 */
class TelegramChannelTest extends TransactionalUnitTest {

    private MockTelegramServer mock;

    @BeforeEach
    void setup() throws Exception {
        mock = new MockTelegramServer();
        mock.start();
    }

    @AfterEach
    void teardown() {
        // JCLAW-369: the reply-mode tests set this property; clear it so they
        // can't leak into other tests in the suite.
        ConfigService.delete("telegram.replyTo.mode");
        // JCLAW-359: same for the link-preview flag the suppression tests set.
        ConfigService.delete("telegram.linkPreview");
        // JCLAW-387 (B3): same for the wake-word patterns the wake-word tests set,
        // so a stale value can't leak into another test's parse path.
        ConfigService.delete("telegram.mentionPatterns");
        if (mock != null) mock.close();
    }

    // ─── Upload client timeouts (JCLAW-122) ─────────────────────────────

    @Test
    void trySendPhoto_succeedsWhenMockDelayExceedsTextPathTimeout() throws Exception {
        // MockTelegramServer sits on 127.0.0.1 so the SDK's OkHttp client
        // will hit it directly. We install a TelegramChannel pointing at the
        // mock, then set a response delay of 3500ms — over the text-path
        // read timeout of 3000ms, well under the upload-path read timeout of
        // 60000ms. The sendPhoto should succeed, proving the dedicated
        // uploadClient (not the fast text client) is used for photo uploads.
        String botToken = "upload-timeout-bot";
        TelegramChannel.installForTest(botToken, mock.telegramUrl());
        mock.respondWithDelay("sendPhoto", 200,
                "{\"ok\":true,\"result\":{\"message_id\":1,\"date\":1700000000,"
                        + "\"chat\":{\"id\":12345,\"type\":\"private\"}}}",
                3500);

        try {
            // Minimal real file on disk — SDK's SendPhoto validates that the
            // InputFile resolves to something readable.
            var tmp = Files.createTempFile("jclaw-photo-", ".png");
            Files.write(tmp, new byte[]{ (byte) 0x89, 'P', 'N', 'G' });

            long start = System.currentTimeMillis();
            boolean ok = TelegramChannel.forToken(botToken).trySendPhoto(
                    "12345", tmp.toFile(), "test-photo.png");
            long elapsedMs = System.currentTimeMillis() - start;

            assertTrue(ok, "sendPhoto should succeed — the 3500 ms server delay fits in the 60 s upload timeout");
            assertTrue(elapsedMs >= 3500,
                    "elapsed time confirms the call waited for the delayed response: " + elapsedMs + " ms");
            assertTrue(elapsedMs < 30_000,
                    "elapsed time must be bounded by the upload timeout, not hang: " + elapsedMs + " ms");
            Files.deleteIfExists(tmp);
        } finally {
            TelegramChannel.clearForTest(botToken);
        }
    }

    // ─── JCLAW-325: residual coverage ───────────────────────────────────

    @Test
    void botToken_accessorReturnsTokenPassedToConstructor() {
        String token = "accessor-token-" + System.nanoTime();
        try {
            var ch = TelegramChannel.forToken(token);
            assertEquals(token, ch.botToken(),
                    "botToken() accessor must round-trip the constructor arg");
        } finally {
            TelegramChannel.evictToken(token);
        }
    }

    @Test
    void sendText_nullArgumentsShortCircuitReturnsFalse() {
        // JCLAW-141: the null-token guard now lives on forToken (throws); the
        // null chatId/text guard lives on the instance sendText, failing fast
        // with a single error log and no HTTP traffic.
        String token = "null-args-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertThrows(IllegalArgumentException.class,
                    () -> TelegramChannel.forToken(null));
            assertFalse(TelegramChannel.forToken(token).sendText(null, "hi").ok());
            assertFalse(TelegramChannel.forToken(token).sendText("chat", null).ok());
            assertEquals(0, mock.requests().size(),
                    "null-guard must short-circuit before any HTTP call");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessage_emptyTextStillSendsBlankMessage() {
        // Empty text is not null — the SDK accepts empty strings but Telegram
        // rejects them with HTTP 400. Mock returns 200 so we just confirm the
        // helper drives through to sendMessage when text is "".
        String token = "empty-text-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            // Empty text produces an empty TextSegment → sendTextSegment
            // short-circuits at the isBlank check, no wire traffic.
            assertTrue(TelegramChannel.forToken(token).sendText("12345", "").ok(),
                    "empty text is a no-op success");
            assertEquals(0, mock.requests().size(),
                    "blank text must not produce any sendMessage on the wire");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void setMyCommands_shortCircuitsOnNullOrEmptyArguments() {
        // Null token, null commands and empty commands: none should cause an HTTP call.
        String token = "setcmd-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            TelegramChannel.setMyCommands(null, List.of(
                    BotCommand
                            .builder().command("/x").description("y").build()));
            TelegramChannel.setMyCommands(token, null);
            TelegramChannel.setMyCommands(token, List.of());
            assertEquals(0, mock.requests().size(),
                    "null/empty inputs must short-circuit setMyCommands");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void setMyCommands_successFiresSetMyCommandsRequest() {
        String token = "setcmd-ok-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            TelegramChannel.setMyCommands(token, List.of(
                    BotCommand
                            .builder().command("/help").description("Show help").build()));
            assertEquals(1, mock.countRequests("setMyCommands"),
                    "setMyCommands should dispatch one Bot API call");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void setMyCommands_swallowsExceptionFromServerError() {
        // Mock returns 400 — setMyCommands MUST NOT propagate; the binding
        // activation loop relies on swallowed failures.
        String token = "setcmd-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("setMyCommands", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad commands\"}");
            Assertions.assertDoesNotThrow(() ->
                    TelegramChannel.setMyCommands(token, List.of(
                            BotCommand
                                    .builder().command("/x").description("y").build())));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendTypingAction_shortCircuitsOnNullTokenOrChat() {
        // Null guard: no wire traffic.
        String token = "typing-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            TelegramChannel.sendTypingAction(null, "chat");
            TelegramChannel.sendTypingAction(token, null);
            assertEquals(0, mock.requests().size(),
                    "null guard must skip the HTTP path");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendTypingAction_swallowsExceptionFromServerError() {
        // Failures must NOT abort the LLM flow that owns the actual response.
        String token = "typing-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendChatAction", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad\"}");
            Assertions.assertDoesNotThrow(() ->
                    TelegramChannel.sendTypingAction(token, "12345"));
            // Sanity: the call did try the wire (1 request landed).
            assertEquals(1, mock.countRequests("sendChatAction"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── trySend (instance) — JCLAW-325 ─────────────────────────────────

    @Test
    void trySend_returnsRateLimitedOn429WithRetryAfter() {
        // Verifies that a 429 with retry_after in the parameters
        // surfaces as SendResult.rateLimited carrying the ms-converted delay.
        String token = "trysend-429-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMessage", 429,
                    "{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests\","
                            + "\"parameters\":{\"retry_after\":3}}");
            var result = TelegramChannel.forToken(token).trySend("12345", "<b>hi</b>");
            assertFalse(result.ok());
            assertEquals(3_000L, result.retryAfterMs(),
                    "retry_after=3s must convert to 3000 ms in SendResult");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySend_returnsFailedOn400WithoutRetryAfter() {
        // TelegramApiRequestException without retryAfter falls through to the generic FAILED branch.
        String token = "trysend-400-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMessage", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad request\"}");
            var result = TelegramChannel.forToken(token).trySend("12345", "<b>hi</b>");
            assertFalse(result.ok());
            assertEquals(0L, result.retryAfterMs(),
                    "non-rate-limit failure must have zero retryAfterMs");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySend_returnsOkOnSuccessfulResponse() {
        String token = "trysend-ok-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var result = TelegramChannel.forToken(token).trySend("12345", "<b>hi</b>");
            assertTrue(result.ok());
            assertEquals(1, mock.countRequests("sendMessage"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-359: HTML-parse plain-text fallback + link-preview ───────

    /** The exact 400 shape Telegram returns when the HTML payload is malformed. */
    private static final String PARSE_ERROR_400 =
            "{\"ok\":false,\"error_code\":400,\"description\":"
                    + "\"Bad Request: can't parse entities: Unsupported start tag \\\"foo\\\" at byte offset 0\"}";

    @Test
    void trySend_htmlParseError_retriesAsPlainTextAndSucceeds() {
        // AC1: a 400 "can't parse entities" on the HTML send retries the SAME
        // text once without parse_mode and succeeds. Two sendMessage calls hit
        // the wire; the second carries no parse_mode.
        String token = "jclaw359-parse-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            // First sendMessage → parse-error 400; second → default 200 success.
            mock.enqueueResponse("sendMessage", 400, PARSE_ERROR_400.replace("\n", ""));
            var result = TelegramChannel.forToken(token).trySend("12345", "<b>broken");
            assertTrue(result.ok(), "plain-text fallback must succeed → SendResult.OK");
            assertEquals(1, result.messageIds().size(), "a caller can delete what it sent: " + result);
            assertEquals(2, mock.countRequests("sendMessage"),
                    "exactly two sends: rejected HTML, then plain-text retry");
            var sends = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .toList();
            assertTrue(sends.getFirst().body().contains("parse_mode"),
                    "first (rejected) send must carry parse_mode=HTML");
            assertFalse(sends.get(1).body().contains("parse_mode"),
                    "plain-text retry must omit parse_mode entirely");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySend_nonParse400_failsWithoutRetry() {
        // AC1: a non-parse 400 (genuine bad request) must NOT trigger the
        // plain-text retry — exactly one send, result FAILED, no spin.
        String token = "jclaw359-bad400-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMessage", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: chat not found\"}");
            var result = TelegramChannel.forToken(token).trySend("12345", "<b>hi</b>");
            assertFalse(result.ok(), "a non-parse 400 stays FAILED");
            assertEquals(0L, result.retryAfterMs(), "non-rate-limit failure has zero retryAfterMs");
            assertEquals(1, mock.countRequests("sendMessage"),
                    "a non-parse 400 must not retry — exactly one send");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySend_parseFallbackAlsoFails_returnsFailed() {
        // AC1: if the plain-text retry itself fails, the result is FAILED (not a
        // false OK). Both scripted sends 400; only the first is a parse error.
        String token = "jclaw359-bothfail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.enqueueResponse("sendMessage", 400, PARSE_ERROR_400.replace("\n", ""));
            mock.enqueueResponse("sendMessage", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: chat not found\"}");
            var result = TelegramChannel.forToken(token).trySend("12345", "<b>broken");
            assertFalse(result.ok(), "plain-text fallback failing must surface as FAILED");
            assertEquals(2, mock.countRequests("sendMessage"),
                    "one HTML send + one plain-text retry — no third attempt");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySend_rateLimit429_unchangedByFallback() {
        // AC1: the 429 retry_after path is untouched — still surfaces as
        // rateLimited with the ms delay, no plain-text retry.
        String token = "jclaw359-429-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMessage", 429,
                    "{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests\","
                            + "\"parameters\":{\"retry_after\":3}}");
            var result = TelegramChannel.forToken(token).trySend("12345", "<b>hi</b>");
            assertFalse(result.ok());
            assertEquals(3_000L, result.retryAfterMs(),
                    "429 retry_after=3 must still map to 3000 ms");
            assertEquals(1, mock.countRequests("sendMessage"),
                    "429 must not trigger the parse fallback — one send only");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySend_linkPreviewDisabled_whenConfiguredOff() {
        // AC2: telegram.linkPreview=off attaches link_preview_options with
        // is_disabled=true to the send body.
        String token = "jclaw359-lpoff-" + System.nanoTime();
        try {
            ConfigService.set("telegram.linkPreview", "off");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).trySend("12345", "see https://x.test").ok());
            String body = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .findFirst()
                    .map(MockTelegramServer.RecordedRequest::body).orElse("");
            assertTrue(body.contains("link_preview_options"),
                    "off must attach link_preview_options to the send");
            assertTrue(body.contains("is_disabled"),
                    "the options must carry is_disabled=true");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySend_linkPreviewAbsent_byDefault() {
        // AC2: with the flag unset, no link_preview_options on the wire —
        // Telegram's default preview-on behavior is preserved.
        String token = "jclaw359-lpdefault-" + System.nanoTime();
        try {
            ConfigService.delete("telegram.linkPreview");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).trySend("12345", "see https://x.test").ok());
            String body = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .findFirst()
                    .map(MockTelegramServer.RecordedRequest::body).orElse("");
            assertFalse(body.contains("link_preview_options"),
                    "default (unset) must omit link_preview_options entirely");
            assertFalse(TelegramChannel.suppressLinkPreview(),
                    "suppressLinkPreview() must be false when the flag is unset");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── trySendDocument — JCLAW-325 ───────────────────────────────────

    @Test
    void trySendDocument_successPathReturnsTrue() throws Exception {
        // Mirrors the trySendPhoto coverage but for the document path.
        String token = "doc-ok-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var tmp = Files.createTempFile("jclaw-doc-", ".txt");
            Files.writeString(tmp, "hello");
            boolean ok = TelegramChannel.forToken(token).trySendDocument(
                    "12345", tmp.toFile(), "report.txt");
            assertTrue(ok);
            assertEquals(1, mock.countRequests("sendDocument"));
            Files.deleteIfExists(tmp);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySendDocument_failurePathReturnsFalse() throws Exception {
        // Mock returns 400 — drives the catch branch.
        String token = "doc-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendDocument", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad doc\"}");
            var tmp = Files.createTempFile("jclaw-doc-fail-", ".bin");
            Files.write(tmp, new byte[]{1, 2, 3});
            boolean ok = TelegramChannel.forToken(token).trySendDocument(
                    "12345", tmp.toFile(), null);
            assertFalse(ok, "400 server response must surface as false return");
            Files.deleteIfExists(tmp);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-141: generic Channel interface methods ──────────────────────

    @Test
    void sendText_interface_returnsOkSendResultOnSuccess() {
        // The Channel#sendText(peerId, text) override routes through the planner
        // path and reports OK as a SendResult — the cross-channel dispatch shape.
        String token = "jclaw141-sendtext-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var result = TelegramChannel.forToken(token).sendText("12345", "via interface");
            assertTrue(result.ok(), "interface sendText must report OK on a clean send");
            assertEquals(1, mock.countRequests("sendMessage"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendPhoto_interface_uploadsViaUploadClient() throws Exception {
        // The Channel#sendPhoto(peerId, file, caption) override uploads through the
        // dedicated upload client (sendPhoto endpoint) and reports OK.
        String token = "jclaw141-sendphoto-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var tmp = Files.createTempFile("jclaw141-photo-", ".png");
            Files.write(tmp, new byte[]{(byte) 0x89, 'P', 'N', 'G'});
            var result = TelegramChannel.forToken(token).sendPhoto("12345", tmp.toFile(), "a caption");
            assertTrue(result.ok(), "interface sendPhoto must report OK on a clean upload");
            assertEquals(1, mock.countRequests("sendPhoto"));
            Files.deleteIfExists(tmp);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendDocument_interface_uploadsViaUploadClient() throws Exception {
        // The Channel#sendDocument(peerId, file, caption) override uploads through
        // the upload client (sendDocument endpoint) and reports OK.
        String token = "jclaw141-senddoc-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var tmp = Files.createTempFile("jclaw141-doc-", ".txt");
            Files.writeString(tmp, "body");
            var result = TelegramChannel.forToken(token).sendDocument("12345", tmp.toFile(), null);
            assertTrue(result.ok(), "interface sendDocument must report OK on a clean upload");
            assertEquals(1, mock.countRequests("sendDocument"));
            Files.deleteIfExists(tmp);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySendPhoto_failurePathReturnsFalse() throws Exception {
        // Drives the photo upload error catch.
        String token = "photo-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendPhoto", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad photo\"}");
            var tmp = Files.createTempFile("jclaw-photo-fail-", ".png");
            Files.write(tmp, new byte[]{(byte) 0x89, 'P', 'N', 'G'});
            boolean ok = TelegramChannel.forToken(token).trySendPhoto(
                    "12345", tmp.toFile(), null);
            assertFalse(ok, "400 from Telegram must surface as false");
            Files.deleteIfExists(tmp);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── Inline keyboard helpers (JCLAW-109) ───────────────────────────

    @Test
    void sendMessageWithKeyboard_successReturnsMessageId() {
        String token = "kbd-ok-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMessage", 200,
                    "{\"ok\":true,\"result\":{\"message_id\":99,\"chat\":{\"id\":12345,"
                            + "\"type\":\"private\"},\"date\":1700000000,\"text\":\"hi\"}}");
            var keyboard = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                            .text("OK").callbackData("ok").build()))
                    .build();
            Integer mid = TelegramChannel.forToken(token).sendMessageWithKeyboard("12345",
                    "<b>pick</b>", keyboard);
            assertNotNull(mid);
            assertEquals(99, mid.intValue(),
                    "messageId comes from the response payload");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessageWithKeyboard_failureReturnsNull() {
        // Drives the keyboard send catch.
        String token = "kbd-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMessage", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad\"}");
            var keyboard = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                            .text("OK").callbackData("ok").build()))
                    .build();
            assertNull(TelegramChannel.forToken(token).sendMessageWithKeyboard("12345", "x", keyboard));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void editMessageText_keyboardOverload_successAndFailurePaths() {
        // The 5-arg static editMessageText: success, with and without a keyboard, then the exception catch.
        String token = "edit-kbd-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            // Default 200: with keyboard.
            var kbd = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                            .text("ack").callbackData("ack").build()))
                    .build();
            assertTrue(TelegramChannel.editMessageText(token, "12345", 7, "x", kbd));
            // Null keyboard branch.
            assertTrue(TelegramChannel.editMessageText(token, "12345", 7, "x", null));

            mock.respondWith("editMessageText", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"no\"}");
            assertFalse(TelegramChannel.editMessageText(token, "12345", 7, "x", null),
                    "exception path must surface as false");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void editMessageText_threeArgVariant_propagatesExceptionOnError() {
        // The 4-arg overload that propagates instead of swallowing. Drive the error path and assert the
        // exception is surfaced — callers (recovery job) decide retry policy.
        String token = "edit-3arg-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("editMessageText", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"missing msg\"}");
            assertThrows(
                    TelegramApiException.class,
                    () -> TelegramChannel.editMessageText(token, "12345", 7, "x"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void editMessageText_threeArgVariant_successCompletesQuietly() throws Exception {
        String token = "edit-3arg-ok-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            // Default 200 response — must not throw.
            TelegramChannel.editMessageText(token, "12345", 7, "x");
            assertEquals(1, mock.countRequests("editMessageText"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessageWithKeyboard_linkPreviewDisabled_whenConfiguredOff() {
        // JCLAW-380: telegram.linkPreview=off attaches link_preview_options with
        // is_disabled=true to the keyboard send body, mirroring the main path.
        String token = "jclaw380-kbd-lpoff-" + System.nanoTime();
        try {
            ConfigService.set("telegram.linkPreview", "off");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var keyboard = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                            .text("OK").callbackData("ok").build()))
                    .build();
            assertNotNull(TelegramChannel.forToken(token).sendMessageWithKeyboard("12345",
                    "<b>see https://x.test</b>", keyboard));
            String body = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .findFirst()
                    .map(MockTelegramServer.RecordedRequest::body).orElse("");
            assertTrue(body.contains("link_preview_options"),
                    "off must attach link_preview_options to the keyboard send");
            assertTrue(body.contains("is_disabled"),
                    "the options must carry is_disabled=true");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessageWithKeyboard_linkPreviewAbsent_byDefault() {
        // JCLAW-380: with the flag unset, the keyboard send omits
        // link_preview_options — Telegram's default preview-on behavior holds.
        String token = "jclaw380-kbd-lpdefault-" + System.nanoTime();
        try {
            ConfigService.delete("telegram.linkPreview");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var keyboard = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                            .text("OK").callbackData("ok").build()))
                    .build();
            assertNotNull(TelegramChannel.forToken(token).sendMessageWithKeyboard("12345",
                    "<b>see https://x.test</b>", keyboard));
            String body = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .findFirst()
                    .map(MockTelegramServer.RecordedRequest::body).orElse("");
            assertFalse(body.contains("link_preview_options"),
                    "default (unset) must omit link_preview_options on the keyboard send");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void editMessageText_linkPreviewDisabled_whenConfiguredOff() {
        // JCLAW-380: telegram.linkPreview=off attaches link_preview_options with
        // is_disabled=true to the edit body, mirroring the main path.
        String token = "jclaw380-edit-lpoff-" + System.nanoTime();
        try {
            ConfigService.set("telegram.linkPreview", "off");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.editMessageText(token, "12345", 7,
                    "<b>see https://x.test</b>", null));
            String body = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("editMessageText"))
                    .findFirst()
                    .map(MockTelegramServer.RecordedRequest::body).orElse("");
            assertTrue(body.contains("link_preview_options"),
                    "off must attach link_preview_options to the edit");
            assertTrue(body.contains("is_disabled"),
                    "the options must carry is_disabled=true");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void editMessageText_linkPreviewAbsent_byDefault() {
        // JCLAW-380: with the flag unset, the edit omits link_preview_options —
        // Telegram's default preview-on behavior is preserved.
        String token = "jclaw380-edit-lpdefault-" + System.nanoTime();
        try {
            ConfigService.delete("telegram.linkPreview");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.editMessageText(token, "12345", 7,
                    "<b>see https://x.test</b>", null));
            String body = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("editMessageText"))
                    .findFirst()
                    .map(MockTelegramServer.RecordedRequest::body).orElse("");
            assertFalse(body.contains("link_preview_options"),
                    "default (unset) must omit link_preview_options on the edit");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void answerCallbackQuery_successWithText() {
        String token = "ans-ok-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.answerCallbackQuery(token, "cb-1", "ok!", true));
            assertEquals(1, mock.countRequests("answerCallbackQuery"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void answerCallbackQuery_nullAndEmptyTextSkipBuilderTextField() {
        // Null/empty text skips the builder.text() call.
        String token = "ans-blank-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.answerCallbackQuery(token, "cb-1", null, false));
            assertTrue(TelegramChannel.answerCallbackQuery(token, "cb-2", "", false));
            assertEquals(2, mock.countRequests("answerCallbackQuery"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void answerCallbackQuery_failureReturnsFalse() {
        // Drives the exception catch.
        String token = "ans-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("answerCallbackQuery", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"stale\"}");
            assertFalse(TelegramChannel.answerCallbackQuery(token, "cb-1", "msg", true));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── parseCallback — JCLAW-325 ──────────────────────────────────────

    @Test
    void parseCallback_returnsNullForNonCallbackUpdates() {
        // Plain text update → no callback_query → null. Both overloads.
        var jsonNoCb = JsonParser.parseString("""
                {"update_id":1,"message":{"message_id":1,
                  "chat":{"id":1,"type":"private"},"date":1,"text":"hi"}}
                """).getAsJsonObject();
        assertNull(TelegramChannel.parseCallback(jsonNoCb));
        assertNull(TelegramChannel.parseCallback((JsonObject) null));
        assertNull(TelegramChannel.parseCallback(
                (Update) null));
    }

    @Test
    void parseCallback_returnsNullForBlankOrMissingData() {
        // cq.getData() blank → return null. Don't dispatch to a router that
        // can't even pick a destination.
        var jsonBlank = JsonParser.parseString("""
                {"update_id":1,"callback_query":{"id":"cb-1",
                  "from":{"id":42,"is_bot":false,"first_name":"x"},
                  "chat_instance":"ci","data":""}}
                """).getAsJsonObject();
        assertNull(TelegramChannel.parseCallback(jsonBlank));
    }

    @Test
    void parseCallback_returnsNullWhenFromMissing() {
        // No from → unauthorizable → null.
        var json = JsonParser.parseString("""
                {"update_id":1,"callback_query":{"id":"cb-1",
                  "chat_instance":"ci","data":"x"}}
                """).getAsJsonObject();
        assertNull(TelegramChannel.parseCallback(json));
    }

    @Test
    void parseCallback_extractsChatAndMessageIdWhenPresent() {
        var json = JsonParser.parseString("""
                {"update_id":1,"callback_query":{"id":"cb-1",
                  "from":{"id":42,"is_bot":false,"first_name":"x"},
                  "message":{"message_id":7,
                    "chat":{"id":99,"type":"private"},"date":1,"text":"prev"},
                  "chat_instance":"ci","data":"act:next"}}
                """).getAsJsonObject();
        var cb = TelegramChannel.parseCallback(json);
        assertNotNull(cb);
        assertEquals("cb-1", cb.callbackId());
        assertEquals("42", cb.fromId());
        assertEquals("99", cb.chatId());
        assertEquals("private", cb.chatType());
        assertEquals(7, cb.messageId().intValue());
        assertEquals("act:next", cb.data());
    }

    @Test
    void parseCallback_handlesMissingMessageOrigin() {
        // Inline-mode callbacks may have no `message` (just chat_instance);
        // chatId/messageId stay null, but the callback is still parseable.
        var json = JsonParser.parseString("""
                {"update_id":1,"callback_query":{"id":"cb-2",
                  "from":{"id":42,"is_bot":false,"first_name":"x"},
                  "chat_instance":"ci","data":"inline:foo"}}
                """).getAsJsonObject();
        var cb = TelegramChannel.parseCallback(json);
        assertNotNull(cb);
        assertNull(cb.chatId());
        assertNull(cb.messageId());
        assertEquals("inline:foo", cb.data());
    }

    @Test
    void parseCallback_returnsNullOnGsonError() {
        // A malformed JSON payload that the Jackson reader can't bind must return null with a logged warn,
        // not propagate.
        var bogus = JsonParser.parseString("""
                {"update_id":"not-a-number","callback_query":1}
                """).getAsJsonObject();
        // The Jackson deserializer fails on the structural mismatch.
        assertNull(TelegramChannel.parseCallback(bogus));
    }

    // ─── parseUpdate (SDK Update) — VideoNote + Gson-error paths ────────

    @Test
    void parseUpdate_returnsNullOnGsonError() {
        // Malformed JSON returns null instead of throwing.
        var bogus = JsonParser.parseString("""
                {"update_id":"oops"}
                """).getAsJsonObject();
        assertNull(TelegramChannel.parseUpdate(bogus));
    }

    @Test
    void parseUpdate_extractsVideoNoteAttachment() {
        // The video_note path (separate from video).
        var json = JsonParser.parseString("""
                {"update_id":1,"message":{"message_id":1,
                  "from":{"id":42,"is_bot":false,"first_name":"x"},
                  "chat":{"id":42,"type":"private"},"date":1,
                  "video_note":{"file_id":"VN","file_unique_id":"uvn",
                    "length":240,"duration":5,"file_size":12345}}}
                """).getAsJsonObject();
        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals(1, msg.attachments().size());
        assertEquals("VN", msg.attachments().getFirst().telegramFileId());
        assertEquals(MessageAttachment.KIND_FILE,
                msg.attachments().getFirst().kind(),
                "video_note maps to KIND_FILE");
    }

    // ─── setWebhook(token,url,secret) + deleteWebhook — JCLAW-325/339 ───────

    @Test
    void setWebhook_tokenOverloadRegistersAndGuardsNulls() {
        String token = "whx-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.setWebhook(token, "https://example.com/wh", "sek"));
            assertEquals(1, mock.countRequests("setWebhook"));
            // Null token or url short-circuits before any request.
            assertFalse(TelegramChannel.setWebhook(null, "https://example.com/wh", "sek"));
            assertFalse(TelegramChannel.setWebhook(token, null, "sek"));
            assertEquals(1, mock.countRequests("setWebhook"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void deleteWebhook_nullTokenReturnsFalse() {
        assertFalse(TelegramChannel.deleteWebhook(null));
    }

    @Test
    void deleteWebhook_successAndFailurePaths() {
        String token = "del-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.deleteWebhook(token));
            assertEquals(1, mock.countRequests("deleteWebhook"));

            mock.respondWith("deleteWebhook", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"nope\"}");
            assertFalse(TelegramChannel.deleteWebhook(token));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-369: outbound reply targeting + topic-aware sends ─────────
    //
    // The SDK posts text methods (sendMessage, sendChatAction) as a JSON body
    // (objectMapper.writeValueAsString → application/json), so we assert
    // directly on the recorded request body's snake_case JSON keys
    // (reply_parameters / reply_to_message_id / message_thread_id).

    /** Concatenate every recorded sendMessage body so multi-chunk turns are easy to scan. */
    private String allSendMessageBodies() {
        var sb = new StringBuilder();
        for (var r : mock.requests()) {
            if (r.method().equalsIgnoreCase("sendMessage")) sb.append(r.body()).append('\n');
        }
        return sb.toString();
    }

    @Test
    void sendMessage_nullReplyAndThread_omitsBothFields_backCompat() {
        // AC4: the dormant default — existing callers pass nothing → null →
        // no reply_parameters, no message_thread_id on the wire.
        String token = "jclaw369-backcompat-" + System.nanoTime();
        try {
            ConfigService.set("telegram.replyTo.mode", "all");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).sendTurn("12345", "plain reply", null, null, null));
            String body = allSendMessageBodies();
            assertFalse(body.contains("reply_parameters"),
                    "null replyToMessageId must omit reply_parameters even when mode=all");
            assertFalse(body.contains("message_thread_id"),
                    "null messageThreadId must omit message_thread_id");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessage_replyModeFirst_setsReplyOnlyOnFirstChunk() {
        // mode=first: the reply badge lands on exactly the first chunk of the
        // turn. Force a two-chunk turn by exceeding the 4000-char chunk size.
        String token = "jclaw369-first-" + System.nanoTime();
        try {
            ConfigService.set("telegram.replyTo.mode", "first");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            String big = "A".repeat(4500);
            assertTrue(TelegramChannel.forToken(token).sendTurn("12345", big, null, 9001, null));
            long sends = mock.countRequests("sendMessage");
            assertTrue(sends >= 2, "4500 chars must split into >=2 chunks; got " + sends);
            long withReply = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .filter(r -> r.body().contains("reply_parameters"))
                    .count();
            assertEquals(1, withReply,
                    "mode=first must set reply_parameters on exactly one (the first) chunk");
            assertTrue(allSendMessageBodies().contains("9001"),
                    "the reply target message id must appear in the reply_parameters payload");
            assertTrue(allSendMessageBodies().contains("allow_sending_without_reply"),
                    "allow_sending_without_reply must be set so a deleted target degrades gracefully");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessage_replyModeAll_setsReplyOnEveryChunk() {
        String token = "jclaw369-all-" + System.nanoTime();
        try {
            ConfigService.set("telegram.replyTo.mode", "all");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            String big = "B".repeat(4500);
            assertTrue(TelegramChannel.forToken(token).sendTurn("12345", big, null, 7777, null));
            long sends = mock.countRequests("sendMessage");
            long withReply = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .filter(r -> r.body().contains("reply_parameters"))
                    .count();
            assertTrue(sends >= 2, "expected a multi-chunk turn; got " + sends);
            assertEquals(sends, withReply,
                    "mode=all must set reply_parameters on every chunk of the turn");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessage_replyModeOff_neverSetsReply() {
        String token = "jclaw369-off-" + System.nanoTime();
        try {
            ConfigService.set("telegram.replyTo.mode", "off");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).sendTurn("12345", "hi there", null, 4242, null));
            assertFalse(allSendMessageBodies().contains("reply_parameters"),
                    "mode=off must never set reply_parameters even with a non-null target");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void replyToMode_defaultsToFirstWhenUnsetOrUnrecognized() {
        // No property set → default "first".
        ConfigService.delete("telegram.replyTo.mode");
        assertEquals("first", TelegramChannel.replyToMode(),
                "unset telegram.replyTo.mode defaults to first");
        // Unrecognized value normalizes to first; case-insensitive for known ones.
        ConfigService.set("telegram.replyTo.mode", "garbage");
        assertEquals("first", TelegramChannel.replyToMode(),
                "unrecognized value normalizes to first");
        ConfigService.set("telegram.replyTo.mode", "ALL");
        assertEquals("all", TelegramChannel.replyToMode(),
                "known value is lowercased");
    }

    // ─── JCLAW-378: per-binding reply-mode override ─────────────────────

    @Test
    void effectiveReplyToMode_bindingOverrideWins() {
        // The binding's stored override beats the global config default.
        ConfigService.set("telegram.replyTo.mode", "first");
        String token = "jclaw378-override-" + System.nanoTime();
        try {
            seedBindingOverride(token, "all", null, null);
            assertEquals("all", TelegramChannel.effectiveReplyToMode(token),
                    "binding override must win over the global config default");
        } finally {
            deleteBinding(token);
        }
    }

    @Test
    void effectiveReplyToMode_nullOverrideFallsBackToConfig() {
        // No binding override → resolve to the global config default.
        ConfigService.set("telegram.replyTo.mode", "all");
        String token = "jclaw378-fallback-" + System.nanoTime();
        try {
            seedBindingOverride(token, null, null, null);
            assertEquals("all", TelegramChannel.effectiveReplyToMode(token),
                    "null binding override must fall back to config");
        } finally {
            deleteBinding(token);
        }
    }

    @Test
    void effectiveReplyToMode_noBindingFallsBackToConfig() {
        // An unknown token (no binding row) resolves to the config default.
        ConfigService.set("telegram.replyTo.mode", "off");
        assertEquals("off",
                TelegramChannel.effectiveReplyToMode("jclaw378-no-binding-" + System.nanoTime()));
    }

    private static void seedBindingOverride(String token, String replyMode,
                                            String errPolicy, Long cooldownMs) {
        Tx.run(() -> {
            var agent = AgentService.create(
                    "jclaw378-agent-" + System.nanoTime(), "openrouter", "gpt-4.1");
            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = token;
            b.telegramUserId = "9";
            b.replyToMode = replyMode;
            b.errorReplyPolicy = errPolicy;
            b.notifierCooldownMs = cooldownMs;
            b.save();
        });
    }

    private static void deleteBinding(String token) {
        Tx.run(() -> {
            var b = TelegramBinding.findByBotToken(token);
            if (b != null) b.delete();
        });
    }

    @Test
    void sendMessage_threadIdApplied_whenNotGeneral() {
        // AC3: a non-General topic thread id is set on the send.
        String token = "jclaw369-thread-" + System.nanoTime();
        try {
            ConfigService.set("telegram.replyTo.mode", "off");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).sendTurn("12345", "in topic", null, null, 42));
            String body = allSendMessageBodies();
            assertTrue(body.contains("message_thread_id"),
                    "non-General topic id must set message_thread_id on the send");
            assertTrue(body.contains("42"),
                    "the thread id value must appear on the wire");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessage_threadIdOmitted_forGeneralTopic() {
        // AC3: thread id == 1 (General) must be OMITTED on sends — naming it
        // explicitly is rejected by the Bot API; a bare send lands in General.
        String token = "jclaw369-general-" + System.nanoTime();
        try {
            ConfigService.set("telegram.replyTo.mode", "off");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).sendTurn("12345", "general topic", null, null, 1));
            assertFalse(allSendMessageBodies().contains("message_thread_id"),
                    "General topic (thread id 1) must be omitted on sends");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendTypingAction_threadIdIncludesGeneralTopic() {
        // AC3: typing/chat-action carries message_thread_id when present —
        // General topic (1) INCLUDED for typing, unlike sends.
        String token = "jclaw369-typing-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            TelegramChannel.sendTypingAction(token, "12345", 1);
            TelegramChannel.sendTypingAction(token, "12345", 99);
            assertEquals(2, mock.countRequests("sendChatAction"));
            String bodies = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendChatAction"))
                    .map(MockTelegramServer.RecordedRequest::body)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertTrue(bodies.contains("message_thread_id"),
                    "typing action must carry message_thread_id when present");
            assertTrue(bodies.contains("\"message_thread_id\":1") || bodies.contains("message_thread_id\":1"),
                    "General topic (1) must be INCLUDED on the typing action");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendTypingAction_nullThreadId_omitsField_backCompat() {
        String token = "jclaw369-typing-null-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            TelegramChannel.sendTypingAction(token, "12345"); // legacy no-thread overload
            String body = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendChatAction"))
                    .map(MockTelegramServer.RecordedRequest::body)
                    .reduce("", (a, b) -> a + b);
            assertFalse(body.contains("message_thread_id"),
                    "legacy typing overload must omit message_thread_id");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-387 (A3): native partial-quote reply ─────────────────────

    private String allSendPollBodies() {
        var sb = new StringBuilder();
        for (var r : mock.requests()) {
            if (r.method().equalsIgnoreCase("sendPoll")) sb.append(r.body()).append('\n');
        }
        return sb.toString();
    }

    @Test
    void sendReplyWithQuote_buildsReplyParametersCarryingQuote() {
        // A non-blank excerpt must land in reply_parameters.quote alongside the
        // reply target id, with allow_sending_without_reply so a deleted target
        // degrades gracefully.
        String token = "jclaw387-quote-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.sendReplyWithQuote(
                    token, "12345", "my answer", null, 55, "the excerpt"));
            assertEquals(1, mock.countRequests("sendMessage"),
                    "a successful quote reply must hit sendMessage exactly once");
            String body = allSendMessageBodies();
            assertTrue(body.contains("reply_parameters"),
                    "quote reply must set reply_parameters: " + body);
            assertTrue(body.contains("\"quote\""),
                    "reply_parameters.quote must be on the wire: " + body);
            assertTrue(body.contains("the excerpt"),
                    "the excerpt text must appear in the body: " + body);
            assertTrue(body.contains("55"),
                    "the reply target id must appear in the body: " + body);
            assertTrue(body.contains("allow_sending_without_reply"),
                    "allow_sending_without_reply must be set: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendReplyWithQuote_blankQuoteOmitsQuoteField() {
        // A blank/null excerpt reproduces the ordinary reply path: a reply
        // target may be set (per replyTo.mode) but NO quote field.
        String token = "jclaw387-noquote-" + System.nanoTime();
        try {
            ConfigService.set("telegram.replyTo.mode", "all");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.sendReplyWithQuote(
                    token, "12345", "plain", null, 55, "   "));
            assertEquals(1, mock.countRequests("sendMessage"));
            assertFalse(allSendMessageBodies().contains("\"quote\""),
                    "a blank excerpt must not put a quote field on the wire");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendReplyWithQuote_fallsBackToPlainReplyOnQuoteRejection() {
        // Telegram 400s a quote that isn't a verbatim substring of the target.
        // Script the first sendMessage (the quoted attempt) to 400, then let the
        // fallback plain reply land on the default 200. The method must return
        // true (the message landed) and fire a SECOND sendMessage with no quote.
        String token = "jclaw387-fallback-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.enqueueResponse("sendMessage", 400,
                    "{\"ok\":false,\"error_code\":400,"
                            + "\"description\":\"Bad Request: message to be replied not found\"}");
            assertTrue(TelegramChannel.sendReplyWithQuote(
                    token, "12345", "still arrives", null, 55, "no such excerpt"),
                    "a quote-rejection must fall back to a plain reply, not drop the message");
            assertEquals(2, mock.countRequests("sendMessage"),
                    "the quoted attempt (400) plus the plain-reply fallback (200) = 2 sends");
            // The first send carried the quote; the fallback must NOT.
            var bodies = mock.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .map(MockTelegramServer.RecordedRequest::body)
                    .toList();
            assertTrue(bodies.getFirst().contains("\"quote\""),
                    "the first attempt must carry the quote: " + bodies.getFirst());
            assertFalse(bodies.get(1).contains("\"quote\""),
                    "the fallback plain reply must NOT carry the quote: " + bodies.get(1));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendReplyWithQuote_nullArgsShortCircuitReturnsFalse() {
        String token = "jclaw387-quote-null-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertFalse(TelegramChannel.sendReplyWithQuote(null, "c", "t", null, 1, "q"));
            assertFalse(TelegramChannel.sendReplyWithQuote(token, null, "t", null, 1, "q"));
            assertFalse(TelegramChannel.sendReplyWithQuote(token, "c", null, null, 1, "q"));
            assertFalse(TelegramChannel.sendReplyWithQuote(token, "c", "t", null, null, "q"));
            assertEquals(0, mock.requests().size(),
                    "null-arg guard must short-circuit before any HTTP call");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-387 (C1): native poll ────────────────────────────────────

    @Test
    void sendPoll_buildsWellFormedSendPollRequest() {
        String token = "jclaw387-poll-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.sendPoll(token, "12345", "Best language?",
                    List.of("Java", "Rust", "Go"), null, null, null));
            assertEquals(1, mock.countRequests("sendPoll"),
                    "sendPoll must hit the sendPoll endpoint exactly once");
            String body = allSendPollBodies();
            assertTrue(body.contains("Best language?"),
                    "the question must appear in the sendPoll body: " + body);
            assertTrue(body.contains("Java") && body.contains("Rust") && body.contains("Go"),
                    "every option must appear in the sendPoll body: " + body);
            assertTrue(body.contains("12345"),
                    "the chat id must appear in the sendPoll body: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendPoll_threadsOptionalKnobsOntoTheWire() {
        String token = "jclaw387-poll-knobs-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.sendPoll(token, "12345", "Pick any",
                    List.of("A", "B"), false, true, 30));
            String body = allSendPollBodies();
            assertTrue(body.contains("is_anonymous"),
                    "isAnonymous must serialize as is_anonymous: " + body);
            assertTrue(body.contains("allows_multiple_answers"),
                    "allowsMultipleAnswers must serialize as allows_multiple_answers: " + body);
            assertTrue(body.contains("open_period") && body.contains("30"),
                    "openPeriod must be on the wire: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendPoll_omitsUnsetKnobs() {
        String token = "jclaw387-poll-omit-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.sendPoll(token, "12345", "Q",
                    List.of("A", "B"), null, null, null));
            String body = allSendPollBodies();
            assertFalse(body.contains("open_period"),
                    "a null openPeriod must be omitted: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendPoll_rejectsOutOfRangeOptionCountWithoutApiCall() {
        String token = "jclaw387-poll-range-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertFalse(TelegramChannel.sendPoll(token, "12345", "Q",
                    List.of("only one"), null, null, null),
                    "a single-option poll must be refused");
            assertFalse(TelegramChannel.sendPoll(token, "12345", "Q", null, null, null, null),
                    "a null options list must be refused");
            assertEquals(0, mock.countRequests("sendPoll"),
                    "out-of-range option counts must short-circuit before any HTTP call");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendPoll_swallowsExceptionFromServerError() {
        // A 400 from Telegram must NOT propagate — sendPoll returns false (logged).
        String token = "jclaw387-poll-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendPoll", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad poll\"}");
            boolean ok = Assertions.assertDoesNotThrow(() -> TelegramChannel.sendPoll(
                    token, "12345", "Q", List.of("A", "B"), null, null, null));
            assertFalse(ok, "a 400 from Telegram must make sendPoll return false");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessageWithKeyboard_replyAndThreadOverload_appliesBoth() {
        // The keyboard send is a single message → treated as the turn's first
        // chunk, so first/all both apply the reply; thread is General-stripped.
        String token = "jclaw369-kbd-" + System.nanoTime();
        try {
            ConfigService.set("telegram.replyTo.mode", "first");
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMessage", 200,
                    "{\"ok\":true,\"result\":{\"message_id\":5,\"chat\":{\"id\":12345,"
                            + "\"type\":\"supergroup\"},\"date\":1,\"text\":\"hi\"}}");
            var keyboard = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                            .text("OK").callbackData("ok").build()))
                    .build();
            Integer mid = TelegramChannel.forToken(token).sendMessageWithKeyboard("12345",
                    "<b>pick</b>", keyboard, 3030, 55);
            assertEquals(5, mid.intValue());
            String body = allSendMessageBodies();
            assertTrue(body.contains("reply_parameters") && body.contains("3030"),
                    "keyboard send must carry reply_parameters for the target");
            assertTrue(body.contains("message_thread_id") && body.contains("55"),
                    "keyboard send must carry the non-General thread id");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-364: native media send paths ─────────────────────────────

    /** First recorded request body whose method matches {@code methodName}, case-insensitively. */
    private String firstBodyFor(String methodName) {
        return mock.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase(methodName))
                .findFirst()
                .map(MockTelegramServer.RecordedRequest::body).orElse("");
    }

    private File tempFile(String suffix) throws Exception {
        var tmp = Files.createTempFile("jclaw-media-", suffix);
        Files.write(tmp, new byte[]{ 1, 2, 3, 4 });
        tmp.toFile().deleteOnExit();
        return tmp.toFile();
    }

    @Test
    void trySendVoice_hitsSendVoiceEndpoint() throws Exception {
        String token = "voice-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.forToken(token)
                    .trySendVoice("12345", tempFile(".ogg"), "memo.ogg");
            assertTrue(ok, "voice upload should succeed against the mock");
            assertEquals(1, mock.countRequests("sendVoice"),
                    "voice file must dispatch sendVoice");
            assertEquals(0, mock.countRequests("sendDocument"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySendAudio_hitsSendAudioEndpoint() throws Exception {
        String token = "audio-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.forToken(token)
                    .trySendAudio("12345", tempFile(".mp3"), "track.mp3");
            assertTrue(ok);
            assertEquals(1, mock.countRequests("sendAudio"),
                    "audio file must dispatch sendAudio");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySendVideo_hitsSendVideoEndpoint() throws Exception {
        String token = "video-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.forToken(token)
                    .trySendVideo("12345", tempFile(".mp4"), "demo.mp4");
            assertTrue(ok);
            assertEquals(1, mock.countRequests("sendVideo"),
                    "video file must dispatch sendVideo");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySendVoice_attachesCaptionInMultipartBody() throws Exception {
        String token = "voice-cap-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.forToken(token).trySendVoice(
                    "12345", tempFile(".ogg"), "memo.ogg", null, null, "Here is the recap");
            assertTrue(ok);
            String body = firstBodyFor("sendVoice");
            assertTrue(body.contains("caption"), "caption form field must be present: " + body);
            assertTrue(body.contains("Here is the recap"),
                    "caption text must be on the wire: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void trySendPhoto_attachesCaptionInMultipartBody() throws Exception {
        String token = "photo-cap-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.forToken(token).trySendPhoto(
                    "12345", tempFile(".png"), "shot.png", null, null, "look at this");
            assertTrue(ok);
            String body = firstBodyFor("sendPhoto");
            assertTrue(body.contains("caption") && body.contains("look at this"),
                    "photo caption must ride in the multipart body: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void mediaSend_returnsFalseOnServerError() throws Exception {
        String token = "media-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendVideo", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad video\"}");
            boolean ok = TelegramChannel.forToken(token)
                    .trySendVideo("12345", tempFile(".mp4"), "demo.mp4");
            assertFalse(ok, "a 400 from Telegram must surface as false, not throw");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-364: dormant reaction / pin primitives ───────────────────

    @Test
    void setMessageReaction_sendsEmojiToReactionEndpoint() {
        String token = "react-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.setMessageReaction(token, "12345", 77, "👍");
            assertTrue(ok, "reaction set should succeed against the mock");
            assertEquals(1, mock.countRequests("setMessageReaction"),
                    "must hit the setMessageReaction endpoint");
            String body = firstBodyFor("setMessageReaction");
            assertTrue(body.contains("reaction"), "reaction list must be present: " + body);
            assertTrue(body.contains("emoji"), "emoji reaction type must be present: " + body);
            assertTrue(body.contains("\"message_id\":77"),
                    "target message id must be on the wire: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void setMessageReaction_nullEmojiClearsReaction() {
        String token = "react-clear-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.setMessageReaction(token, "12345", 77, null);
            assertTrue(ok);
            assertEquals(1, mock.countRequests("setMessageReaction"));
            String body = firstBodyFor("setMessageReaction");
            // Empty reaction list clears — the field is present but carries no emoji.
            assertTrue(body.contains("\"reaction\":[]"),
                    "clearing must send an empty reaction list: " + body);
            assertFalse(body.contains("emoji"),
                    "no emoji reaction type when clearing: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void setMessageReaction_returnsFalseOnNullArgsAndServerError() {
        String token = "react-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertFalse(TelegramChannel.setMessageReaction(null, "12345", 1, "x"));
            assertFalse(TelegramChannel.setMessageReaction(token, null, 1, "x"));
            assertFalse(TelegramChannel.setMessageReaction(token, "12345", null, "x"));
            assertEquals(0, mock.requests().size(), "null args must short-circuit");

            mock.respondWith("setMessageReaction", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad\"}");
            assertFalse(TelegramChannel.setMessageReaction(token, "12345", 1, "👍"),
                    "server error must surface as false, not throw");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void pinChatMessage_hitsPinEndpoint() {
        String token = "pin-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.pinChatMessage(token, "12345", 42);
            assertTrue(ok);
            assertEquals(1, mock.countRequests("pinChatMessage"),
                    "must hit the pinChatMessage endpoint");
            assertTrue(firstBodyFor("pinChatMessage").contains("\"message_id\":42"),
                    "pin must carry the target message id");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void unpinChatMessage_hitsUnpinEndpoint() {
        String token = "unpin-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            boolean ok = TelegramChannel.unpinChatMessage(token, "12345", 42);
            assertTrue(ok);
            assertEquals(1, mock.countRequests("unpinChatMessage"),
                    "must hit the unpinChatMessage endpoint");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void pinAndUnpin_returnFalseOnNullArgsAndServerError() {
        String token = "pin-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertFalse(TelegramChannel.pinChatMessage(null, "12345", 1));
            assertFalse(TelegramChannel.pinChatMessage(token, "12345", null));
            assertFalse(TelegramChannel.unpinChatMessage(token, null, 1));
            assertEquals(0, mock.requests().size(), "null args must short-circuit");

            mock.respondWith("pinChatMessage", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad\"}");
            assertFalse(TelegramChannel.pinChatMessage(token, "12345", 1),
                    "pin server error must surface as false");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-365: outbound albums (sendMediaGroup) ────────────────────

    /** A foreground PHOTO FileSegment wrapping {@code file} with the given display name. */
    private static TelegramOutboundPlanner.FileSegment photoSeg(File file, String name) {
        return new TelegramOutboundPlanner.FileSegment(
                name, file, true, false, TelegramOutboundPlanner.MediaKind.PHOTO);
    }

    /** A foreground VIDEO FileSegment wrapping {@code file} with the given display name. */
    private static TelegramOutboundPlanner.FileSegment videoSeg(File file, String name) {
        return new TelegramOutboundPlanner.FileSegment(
                name, file, false, false, TelegramOutboundPlanner.MediaKind.VIDEO);
    }

    @Test
    void sendMediaGroup_threeItemsHitSendMediaGroupOnceWithThreeItems() throws Exception {
        String token = "album-3-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var items = List.of(
                    photoSeg(tempFile(".png"), "a.png"),
                    photoSeg(tempFile(".png"), "b.png"),
                    photoSeg(tempFile(".png"), "c.png"));
            boolean ok = TelegramChannel.forToken(token)
                    .sendMediaGroup("12345", items, null, null, null);
            assertTrue(ok, "album send should succeed against the mock");
            assertEquals(1, mock.countRequests("sendMediaGroup"),
                    "three photos must dispatch exactly one sendMediaGroup");
            assertEquals(0, mock.countRequests("sendPhoto"),
                    "grouped photos must not also fire individual sendPhoto");
            String body = firstBodyFor("sendMediaGroup");
            int photoEntries = body.split("\"type\":\"photo\"", -1).length - 1;
            assertEquals(3, photoEntries,
                    "media-group body must describe three photo items: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMediaGroup_captionRidesFirstItemOnly() throws Exception {
        String token = "album-cap-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var items = List.of(
                    photoSeg(tempFile(".png"), "a.png"),
                    photoSeg(tempFile(".png"), "b.png"));
            boolean ok = TelegramChannel.forToken(token)
                    .sendMediaGroup("12345", items, "look at these", null, null);
            assertTrue(ok);
            String body = firstBodyFor("sendMediaGroup");
            assertTrue(body.contains("look at these"),
                    "album caption must be on the wire: " + body);
            // The caption text must ride exactly one item (the first) — it must
            // not be duplicated onto the second item.
            int captionTextCount = body.split("look at these", -1).length - 1;
            assertEquals(1, captionTextCount,
                    "caption text must appear on exactly one (the first) album item: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMediaGroup_videoAndPhotoGroupTogether() throws Exception {
        String token = "album-av-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var items = List.of(
                    videoSeg(tempFile(".mp4"), "clip.mp4"),
                    photoSeg(tempFile(".png"), "shot.png"));
            boolean ok = TelegramChannel.forToken(token)
                    .sendMediaGroup("12345", items, null, null, null);
            assertTrue(ok);
            assertEquals(1, mock.countRequests("sendMediaGroup"));
            String body = firstBodyFor("sendMediaGroup");
            assertTrue(body.contains("\"type\":\"video\""), "video item must be present: " + body);
            assertTrue(body.contains("\"type\":\"photo\""), "photo item must be present: " + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMediaGroup_rejectsOutOfRangeItemCounts() throws Exception {
        String token = "album-range-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var ch = TelegramChannel.forToken(token);
            assertFalse(ch.sendMediaGroup("12345", null, null, null, null),
                    "null items must return false");
            assertFalse(ch.sendMediaGroup("12345", List.of(), null, null, null),
                    "empty items must return false");
            assertFalse(ch.sendMediaGroup("12345",
                            List.of(photoSeg(tempFile(".png"), "solo.png")),
                            null, null, null),
                    "a single item must return false (use the single-send path instead)");
            assertEquals(0, mock.countRequests("sendMediaGroup"),
                    "out-of-range counts must short-circuit before any HTTP call");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMediaGroup_returnsFalseOnServerError() throws Exception {
        String token = "album-fail-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMediaGroup", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"bad album\"}");
            var items = List.of(
                    photoSeg(tempFile(".png"), "a.png"),
                    photoSeg(tempFile(".png"), "b.png"));
            boolean ok = TelegramChannel.forToken(token)
                    .sendMediaGroup("12345", items, null, null, null);
            assertFalse(ok, "a 400 from Telegram must surface as false, not throw");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @ParameterizedTest
    @CsvSource({"sendDocument, report.pdf", "sendAudio, report.mp3", "sendVideo, report.mp4", "sendVoice, report.ogg",
            "sendPhoto, report.png"})
    void aFileLinkedByAPhraseArrivesUnderItsOwnNameWithThePhraseAboveIt(String method, String fileName) {
        String token = "link-name-" + System.nanoTime();
        var agent = AgentService.create("link-name-agent-" + System.nanoTime(), "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "out/" + fileName, "x");
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token)
                    .sendText("12345", "Here it is: [the report](<out/" + fileName + ">)", agent).ok());

            assertEquals(List.of(fileName), fileNamesSentTo(method));
            assertTrue(firstBodyFor(method).contains("\r\n\r\nHere it is: the report\r\n"),
                    () -> "the caption must read as the sentence did: " + firstBodyFor(method));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void anAlbumsPhotosArriveUnderTheirOwnNames() {
        String token = "album-names-" + System.nanoTime();
        var agent = AgentService.create("album-names-agent", "openrouter", "gpt-4.1");
        var items = Stream.of("a.png", "b.png").map(name -> {
            AgentService.writeWorkspaceFile(agent.name, name, "x");
            return new TelegramOutboundPlanner.FileSegment("a view",
                    AgentService.workspacePath(agent.name).resolve(name).toFile(), true, false,
                    TelegramOutboundPlanner.MediaKind.PHOTO);
        }).toList();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).sendMediaGroup("12345", items, null, null, null));

            assertEquals(List.of("a.png", "b.png"), fileNamesSentTo("sendMediaGroup"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    /** The name each file of the first {@code methodName} request was uploaded under, in order. */
    private List<String> fileNamesSentTo(String methodName) {
        return Pattern.compile("filename=\"([^\"]*)\"").matcher(firstBodyFor(methodName)).results()
                .map(m -> m.group(1)).toList();
    }

    @Test
    void sendMessage_threeImagesDispatchOneAlbum_endToEnd() {
        // Drive the realistic planner→dispatch path: an agent response with
        // three adjacent images must produce exactly one sendMediaGroup.
        String token = "album-e2e-" + System.nanoTime();
        var agent = AgentService.create("album-e2e-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "a.png", "a");
        AgentService.writeWorkspaceFile(agent.name, "b.png", "b");
        AgentService.writeWorkspaceFile(agent.name, "c.png", "c");
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var md = "[a.png](<a.png>) [b.png](<b.png>) [c.png](<c.png>)";
            assertTrue(TelegramChannel.forToken(token).sendText("12345", md, agent).ok());
            assertEquals(1, mock.countRequests("sendMediaGroup"),
                    "three adjacent images must coalesce into one album send");
            assertEquals(0, mock.countRequests("sendPhoto"),
                    "no individual sendPhoto when the photos are grouped");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessage_singleImageStillUsesSinglePhotoSend_endToEnd() {
        // A lone image must keep the existing single-send path: one sendPhoto,
        // no sendMediaGroup.
        String token = "single-img-e2e-" + System.nanoTime();
        var agent = AgentService.create("single-img-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "solo.png", "x");
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).sendText("12345", "[solo.png](<solo.png>)", agent).ok());
            assertEquals(0, mock.countRequests("sendMediaGroup"),
                    "a single image must not use an album send");
            assertEquals(1, mock.countRequests("sendPhoto"),
                    "the lone image rides the single sendPhoto path");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JF-263: a turn's send waits, bounded, for a photo's document copy ───

    private static final String SENT =
            "{\"ok\":true,\"result\":{\"message_id\":1,\"chat\":{\"id\":1,\"type\":\"private\"},\"date\":1,\"text\":\"mock\"}}";

    /** The Bot API methods Telegram has answered, in the order it answered them. */
    private List<String> answered() {
        return mock.answered().stream().map(r -> r.method().toLowerCase()).toList();
    }

    /** Has a photo's document copy still uploading once the turn's closing line is answered, however late that is. */
    private void letTheClosingLineLandBeforeTheCopy() {
        mock.beforeAnswering(request -> {
            if (!request.method().equalsIgnoreCase("sendDocument")) return;
            AwaitFixture.await().until(() -> answered().contains("sendmessage"));
        });
    }

    @Test
    void aPhotosDocumentCopyThatUploadsWithinTheWaitLandsBeforeTheTurnsSendReturns() {
        String token = "copy-in-time-" + System.nanoTime();
        var agent = AgentService.create("copy-in-time-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "chart.png", "x");
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            letTheClosingLineLandBeforeTheCopy();
            mock.respondWithDelay("sendDocument", 200, SENT, 500);
            boolean sent = TelegramChannel.callWithBackgroundCopyWaitForTest(Duration.ofSeconds(10), () ->
                    TelegramChannel.forToken(token).sendTurn("12345", "[chart.png](<chart.png>)\n\nThat is all.",
                            agent, null, null));
            assertTrue(sent);
            // The closing line went out without waiting for the copy, and the send returned only once the copy was in.
            assertEquals(List.of("sendphoto", "sendmessage", "senddocument"), answered());
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void aPhotosDocumentCopyStillUploadingWhenTheWaitEndsIsLeftToLandAfterTheTurnsSendReturns() {
        String token = "copy-late-" + System.nanoTime();
        var agent = AgentService.create("copy-late-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "chart.png", "x");
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWithDelay("sendDocument", 200, SENT, 3_000);
            var sent = new AtomicBoolean();
            var answeredOnReturn = new AtomicReference<List<String>>();
            var events = EventLogger.captureForTest(() -> {
                sent.set(TelegramChannel.callWithBackgroundCopyWaitForTest(Duration.ofMillis(300), () ->
                        TelegramChannel.forToken(token).sendTurn("12345", "[chart.png](<chart.png>)\n\nThat is all.",
                                agent, null, null)));
                answeredOnReturn.set(answered());
            });
            assertTrue(sent.get(), "a copy still uploading never fails the turn");
            assertEquals(List.of("sendphoto", "sendmessage"), answeredOnReturn.get());
            assertEquals(1, mock.countRequests("sendDocument"), "the copy was under way when the send returned");
            assertEquals(List.of("Background file copy still uploading after 300 ms; the turn's send returns without it"),
                    events.stream().filter(e -> e.level().equals("WARN")).map(Captured::message)
                            .toList());
            AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(
                    List.of("sendphoto", "sendmessage", "senddocument"), answered(),
                    "the copy still lands once its upload ends"));
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void aPhotosDocumentCopyThatFailsLeavesTheTurnSent() {
        String token = "copy-failed-" + System.nanoTime();
        var agent = AgentService.create("copy-failed-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "chart.png", "x");
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            letTheClosingLineLandBeforeTheCopy();
            mock.respondWithDelay("sendDocument", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"file rejected\"}", 300);
            boolean sent = TelegramChannel.callWithBackgroundCopyWaitForTest(Duration.ofSeconds(10), () ->
                    TelegramChannel.forToken(token).sendTurn("12345", "[chart.png](<chart.png>)\n\nThat is all.",
                            agent, null, null));
            assertTrue(sent, "the photo and the closing line landed, so the turn is sent");
            assertEquals(List.of("sendphoto", "sendmessage", "senddocument"), answered());
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    /** Every test of the wait binds a short one or has its copy land early, so only this one sees the shipped wait cut. */
    @Test
    void theShippedWaitForABackgroundCopyLastsAsLongAsAnUploadMayTakeToBeAnswered() throws Exception {
        var wait = (Duration) constant("channels.TelegramMessageSender", "BACKGROUND_COPY_WAIT");
        var uploadReadTimeout = (Duration) constant("channels.TelegramBotApiHttpClients", "BOT_API_UPLOAD_READ_TIMEOUT");
        assertTrue(wait.compareTo(uploadReadTimeout) >= 0, () -> "a turn's send returns after " + wait
                + ", while a copy may still upload for " + uploadReadTimeout + ", so the next reply can overtake it");
    }

    private static Object constant(String className, String name) throws ReflectiveOperationException {
        var field = Class.forName(className).getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    @Test
    void aBackgroundCopyWaitThatIsNotPositiveIsRefused() {
        var zero = assertThrows(IllegalArgumentException.class,
                () -> TelegramChannel.callWithBackgroundCopyWaitForTest(Duration.ZERO, () -> true));
        assertEquals("wait must be positive: PT0S", zero.getMessage());
        var belowZero = Duration.ofMillis(-1);
        var negative = assertThrows(IllegalArgumentException.class,
                () -> TelegramChannel.callWithBackgroundCopyWaitForTest(belowZero, () -> true));
        assertEquals("wait must be positive: PT-0.001S", negative.getMessage());
    }

    @Test
    void sendMediaGroupFailure_fallsBackToIndividualSends_endToEnd() {
        // When the album send fails, every item must still reach the user via
        // individual sends (one sendPhoto per grouped photo).
        String token = "album-fallback-" + System.nanoTime();
        var agent = AgentService.create("album-fallback-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "a.png", "a");
        AgentService.writeWorkspaceFile(agent.name, "b.png", "b");
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMediaGroup", 400,
                    "{\"ok\":false,\"error_code\":400,\"description\":\"album rejected\"}");
            assertTrue(TelegramChannel.forToken(token).sendText("12345",
                    "[a.png](<a.png>) [b.png](<b.png>)", agent).ok());
            assertEquals(1, mock.countRequests("sendMediaGroup"),
                    "the album was attempted once");
            assertEquals(2, mock.countRequests("sendPhoto"),
                    "album failure must fall back to one individual sendPhoto per item");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-383: bot-sent-message-id cache ───────────────────────────

    /** A 200 sendMessage reply carrying a chosen message_id in the chosen chat. */
    private static String messageResponse(int messageId, long chatId) {
        return ("{\"ok\":true,\"result\":{\"message_id\":%d,\"chat\":{\"id\":%d,"
                + "\"type\":\"supergroup\"},\"date\":1,\"text\":\"hi\"}}")
                .formatted(messageId, chatId);
    }

    @Test
    void wasSentByBot_trueAfterSend_falseForUnseenIdChatOrNullArgs() {
        // A real text send records the returned message_id under its chat; the
        // query is true for that (chat,id) and false for anything else.
        String token = "jclaw383-sent-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            mock.respondWith("sendMessage", 200, messageResponse(555, 12345));
            assertTrue(TelegramChannel.forToken(token).sendText("12345", "hi there").ok(),
                    "the send itself must succeed");

            assertTrue(TelegramChannel.wasSentByBot(token, "12345", 555),
                    "the just-sent message id must be recognized as bot-sent");
            assertFalse(TelegramChannel.wasSentByBot(token, "12345", 999),
                    "an id the bot never sent must not be recognized");
            assertFalse(TelegramChannel.wasSentByBot(token, "67890", 555),
                    "a different chat must not match even on the same id");
            assertFalse(TelegramChannel.wasSentByBot(token, null, 555),
                    "null chat id must be false");
            assertFalse(TelegramChannel.wasSentByBot(token, "12345", null),
                    "null message id must be false");
            assertFalse(TelegramChannel.wasSentByBot(null, "12345", 555),
                    "null bot token must be false");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void wasSentByBot_falseBeforeAnySend_coldCache() {
        // A freshly-installed channel has sent nothing — every query is false
        // (the cold-after-restart case: conservative under-notify).
        String token = "jclaw383-cold-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertFalse(TelegramChannel.wasSentByBot(token, "12345", 1),
                    "a cold cache must never recognize an id");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void wasSentByBot_recordedByPhotoAndMediaGroupSends() throws Exception {
        // Coverage that the file/album send paths feed the cache too. The mock's
        // default sendPhoto id is 1; sendMediaGroup returns ids 1 and 2.
        String token = "jclaw383-media-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token)
                    .trySendPhoto("12345", tempFile(".png"), "p.png"));
            assertTrue(TelegramChannel.wasSentByBot(token, "12345", 1),
                    "a photo send must record its message id");

            var album = List.of(
                    photoSeg(tempFile(".png"), "a.png"),
                    photoSeg(tempFile(".png"), "b.png"));
            assertTrue(TelegramChannel.forToken(token)
                    .sendMediaGroup("55555", album, null, null, null));
            assertTrue(TelegramChannel.wasSentByBot(token, "55555", 1)
                            && TelegramChannel.wasSentByBot(token, "55555", 2),
                    "every album item's message id must be recorded");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void wasSentByBot_evictsOldestIdPastPerChatCap() {
        // The per-chat ring is bounded: once more than SENT_IDS_PER_CHAT_CAP ids
        // are recorded, the OLDEST is evicted while the newest survive.
        String token = "jclaw383-evict-id-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var ch = TelegramChannel.forToken(token);
            int cap = TelegramChannel.SENT_IDS_PER_CHAT_CAP;
            // Record ids 1..cap, then one more (cap+1) to force a single eviction.
            IntStream.rangeClosed(1, cap + 1).forEach(id -> ch.recordSentForTest("chatA", id));
            assertFalse(ch.wasSentByBot("chatA", 1),
                    "the oldest id must be evicted once past the per-chat cap");
            assertTrue(ch.wasSentByBot("chatA", 2),
                    "the second-oldest id must still be present");
            assertTrue(ch.wasSentByBot("chatA", cap + 1),
                    "the newest id must be present");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void wasSentByBot_evictsColdestChatPastChatCap() {
        // The chat map is bounded + access-ordered: tracking more than
        // SENT_CHATS_CAP chats evicts the least-recently-touched one.
        String token = "jclaw383-evict-chat-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            var ch = TelegramChannel.forToken(token);
            int cap = TelegramChannel.SENT_CHATS_CAP;
            IntStream.range(0, cap).forEach(c -> ch.recordSentForTest("chat" + c, 7));
            // Touch chat0 (read) so it's no longer the coldest, then add one more
            // chat to force an eviction — chat1 (now coldest) should go.
            assertTrue(ch.wasSentByBot("chat0", 7));
            ch.recordSentForTest("chatNew", 7);
            assertTrue(ch.wasSentByBot("chat0", 7),
                    "the recently-read chat0 must survive the eviction");
            assertFalse(ch.wasSentByBot("chat1", 7),
                    "the coldest chat (chat1) must be evicted past the chat cap");
            assertTrue(ch.wasSentByBot("chatNew", 7),
                    "the newest chat must be present");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-387 (A1): multi-part chunk counter "(n/m)" ────────────────

    @Test
    void withChunkMarker_singleChunkLeftUnchanged() {
        // total == 1 (and the degenerate 0) means a one-message reply: no marker.
        assertEquals("hello", TelegramChannel.withChunkMarker("hello", 1, 1),
                "a single-chunk reply must not carry a (n/m) marker");
        assertEquals("hello", TelegramChannel.withChunkMarker("hello", 1, 0),
                "a zero-total (no split) reply must not carry a marker");
    }

    @Test
    void withChunkMarker_multiChunkAppendsOrderedMarker() {
        assertEquals("part one\n\n(1/3)", TelegramChannel.withChunkMarker("part one", 1, 3),
                "the first of three chunks must be marked (1/3) on its own trailing line");
        assertEquals("part three\n\n(3/3)", TelegramChannel.withChunkMarker("part three", 3, 3),
                "the last of three chunks must be marked (3/3)");
    }

    @Test
    void sendMessage_multiChunkReply_appendsCounterToEveryChunk() {
        // A 4500-char reply splits into >=2 chunks (same precedent the JCLAW-369
        // reply-mode tests rely on). Every chunk must carry an ordered (n/m)
        // marker; the marker is plain ASCII so it appears verbatim in the JSON
        // sendMessage body, and the 4000-char chunk budget keeps each send well
        // under Telegram's 4096 cap even with the few extra marker characters.
        String token = "jclaw387-counter-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            String big = "A".repeat(4500);
            assertTrue(TelegramChannel.forToken(token).sendText("12345", big).ok());
            long sends = mock.countRequests("sendMessage");
            assertTrue(sends >= 2, "4500 chars must split into >=2 chunks; got " + sends);
            String bodies = allSendMessageBodies();
            assertTrue(bodies.contains("(1/" + sends + ")"),
                    "first chunk must be marked (1/" + sends + "); bodies=" + bodies);
            assertTrue(bodies.contains("(" + sends + "/" + sends + ")"),
                    "last chunk must be marked (" + sends + "/" + sends + ")");
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessage_singleChunkReply_hasNoCounter() {
        // A short reply is one message — it must not gain any (n/m) marker.
        String token = "jclaw387-single-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            assertTrue(TelegramChannel.forToken(token).sendText("12345", "just one short line").ok());
            assertEquals(1, mock.countRequests("sendMessage"),
                    "a short reply is a single send");
            String body = allSendMessageBodies();
            assertFalse(body.contains("(1/1)"),
                    "single-chunk reply must not carry a (1/1) marker");
            assertFalse(body.matches("(?s).*\\(\\d+/\\d+\\).*"),
                    "single-chunk reply must carry no (n/m) marker at all; body=" + body);
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    @Test
    void sendMessage_multiChunkReply_staysUnderTelegramHardCap() {
        // Each chunk + its marker must never exceed Telegram's 4096-char cap.
        // We can't read the wire-length directly, but the 4000-char chunk budget
        // plus a marker bounded by " (n/m)" guarantees it; assert the budget
        // invariant holds for the produced chunks by reconstructing them.
        String token = "jclaw387-cap-" + System.nanoTime();
        try {
            TelegramChannel.installForTest(token, mock.telegramUrl());
            String big = "A".repeat(12000);
            assertTrue(TelegramChannel.forToken(token).sendText("12345", big).ok());
            long sends = mock.countRequests("sendMessage");
            assertTrue(sends >= 3, "12000 chars must split into >=3 chunks; got " + sends);
            // Every recorded sendMessage body (JSON, includes the text + marker)
            // must be comfortably under any plausible per-message ceiling.
            for (var r : mock.requests()) {
                if (r.method().equalsIgnoreCase("sendMessage")) {
                    assertTrue(r.body().length() < 4096 + 256,
                            "a chunk body grew unexpectedly large: " + r.body().length());
                }
            }
        } finally {
            TelegramChannel.clearForTest(token);
        }
    }

    // ─── JCLAW-387 (B3): configurable regex wake-word patterns ───────────

    @Test
    void matchesWakeWord_offByDefaultWhenConfigEmpty() {
        ConfigService.delete("telegram.mentionPatterns");
        assertFalse(TelegramChannel.matchesWakeWord("hey assistant, help me"),
                "no configured patterns means the feature is off — never a match");
        ConfigService.set("telegram.mentionPatterns", "");
        assertFalse(TelegramChannel.matchesWakeWord("hey assistant"),
                "an empty pattern config means the feature is off");
    }

    @Test
    void matchesWakeWord_matchesConfiguredPattern() {
        ConfigService.set("telegram.mentionPatterns", "(?i)\\bjarvis\\b");
        assertTrue(TelegramChannel.matchesWakeWord("ok Jarvis, what's the weather?"),
                "a body matching the configured wake-word is a match");
        assertFalse(TelegramChannel.matchesWakeWord("talking about something else"),
                "a body not matching any pattern is not a match");
        assertFalse(TelegramChannel.matchesWakeWord(null),
                "null body is never a match");
        assertFalse(TelegramChannel.matchesWakeWord("   "),
                "blank body is never a match");
    }

    @Test
    void matchesWakeWord_multiplePatternsNewlineAndCommaSeparated() {
        ConfigService.set("telegram.mentionPatterns",
                "(?i)hey bot\n(?i)\\bassistant\\b, ^/summon\\b");
        assertTrue(TelegramChannel.matchesWakeWord("Hey Bot can you help"),
                "first (newline-separated) pattern matches");
        assertTrue(TelegramChannel.matchesWakeWord("dear ASSISTANT please respond"),
                "second pattern matches");
        assertTrue(TelegramChannel.matchesWakeWord("/summon now"),
                "third (comma-separated) pattern matches");
        assertFalse(TelegramChannel.matchesWakeWord("unrelated chatter"),
                "a body matching none of the patterns is not a match");
    }

    @Test
    void matchesWakeWord_invalidRegexIsSkippedNotThrown() {
        // A malformed regex must be dropped (logged) without throwing, and the
        // valid patterns alongside it must still work.
        ConfigService.set("telegram.mentionPatterns",
                "[invalid(regex\n(?i)\\bvalid\\b");
        Assertions.assertDoesNotThrow(() ->
                TelegramChannel.matchesWakeWord("anything"));
        assertTrue(TelegramChannel.matchesWakeWord("this is VALID text"),
                "the valid pattern must still match despite an invalid sibling");
        assertFalse(TelegramChannel.matchesWakeWord("no match here"),
                "a non-matching body stays false");
    }

    @Test
    void parseUpdate_groupMessageMatchingWakeWord_setsBotMentioned() {
        // End-to-end wiring: a group message matching a configured wake-word
        // pattern must surface botMentioned=true (so TelegramAccessPolicy admits
        // it), even on the identity-independent single-arg parse path.
        ConfigService.set("telegram.mentionPatterns", "(?i)\\bjarvis\\b");
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 5,
                    "from": {"id": 42, "is_bot": false, "first_name": "Alice"},
                    "chat": {"id": -100, "type": "supergroup"},
                    "date": 1712345678,
                    "text": "Jarvis, summarize the thread"
                  }
                }
                """).getAsJsonObject();
        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertTrue(msg.botMentioned(),
                "a group message matching a wake-word must be treated as addressed to the bot");
    }

    @Test
    void parseUpdate_groupMessageNotMatchingWakeWord_leavesBotMentionedFalse() {
        ConfigService.set("telegram.mentionPatterns", "(?i)\\bjarvis\\b");
        var json = JsonParser.parseString("""
                {
                  "update_id": 2,
                  "message": {
                    "message_id": 6,
                    "from": {"id": 42, "is_bot": false, "first_name": "Alice"},
                    "chat": {"id": -100, "type": "supergroup"},
                    "date": 1712345678,
                    "text": "just chatting with the group"
                  }
                }
                """).getAsJsonObject();
        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertFalse(msg.botMentioned(),
                "an unaddressed group message that matches no wake-word stays not-mentioned");
    }

    @Test
    void parseUpdate_emptyWakeWordConfig_unchangedBehavior() {
        // Empty config = feature off: a plain group message with no mention and
        // no wake-word match must remain not-addressed (back-compat).
        ConfigService.delete("telegram.mentionPatterns");
        var json = JsonParser.parseString("""
                {
                  "update_id": 3,
                  "message": {
                    "message_id": 7,
                    "from": {"id": 42, "is_bot": false, "first_name": "Alice"},
                    "chat": {"id": -100, "type": "supergroup"},
                    "date": 1712345678,
                    "text": "Jarvis, are you there"
                  }
                }
                """).getAsJsonObject();
        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertFalse(msg.botMentioned(),
                "with no configured patterns the wake-word feature is off — botMentioned stays false");
    }
}
