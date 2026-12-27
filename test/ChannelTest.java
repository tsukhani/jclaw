import channels.Channel;
import channels.ChannelRegistry;
import channels.ChannelTransport;
import channels.SlackChannel;
import channels.TelegramChannel;
import channels.WebChannel;
import channels.WhatsAppChannel;
import com.google.gson.JsonParser;
import models.Agent;
import models.ChannelConfig;
import models.Conversation;
import models.MessageAttachment;
import models.SlackBinding;
import models.TelegramBinding;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import services.AgentService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

class ChannelTest extends TransactionalUnitTest {

    // === Telegram ===

    @Test
    void telegramParseValidUpdate() {
        var json = JsonParser.parseString("""
                {
                    "update_id": 12345,
                    "message": {
                        "message_id": 1,
                        "from": {"id": 999, "is_bot": false, "first_name": "John", "username": "john_doe"},
                        "chat": {"id": 999, "type": "private"},
                        "date": 1712345678,
                        "text": "Hello bot"
                    }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals("999", msg.chatId());
        assertEquals("Hello bot", msg.text());
        assertEquals("999", msg.fromId());
        assertEquals("john_doe", msg.fromUsername());
    }

    @Test
    void telegramParseNonMessageUpdate() {
        var json = JsonParser.parseString("""
                {"update_id": 12345, "edited_message": {"text": "edited"}}
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNull(msg);
    }

    @Test
    void telegramParseTrulyEmptyUpdateReturnsNull() {
        // No text, no caption, no attachments — nothing to act on. JCLAW-136
        // preserved the null-return for this case so webhook handlers still
        // bail out cleanly on unhandled update shapes.
        var json = JsonParser.parseString("""
                {"update_id": 12345, "message": {"message_id": 1, "chat": {"id": 999}}}
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNull(msg);
    }

    // === JCLAW-136: inbound attachment parsing ===

    @Test
    void telegramParsePhotoWithCaption() {
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 1,
                    "from": {"id": 42, "is_bot": false, "first_name": "X"},
                    "chat": {"id": 42, "type": "private"},
                    "date": 1712345678,
                    "caption": "look at this",
                    "photo": [
                      {"file_id": "SMALL", "file_unique_id": "us", "file_size": 100, "width": 90, "height": 51},
                      {"file_id": "LARGE", "file_unique_id": "ul", "file_size": 20000, "width": 1280, "height": 720}
                    ]
                  }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals("look at this", msg.text());
        assertEquals(1, msg.attachments().size());
        var att = msg.attachments().getFirst();
        assertEquals("LARGE", att.telegramFileId(),
                "highest-resolution PhotoSize (last in array) must win");
        assertEquals(MessageAttachment.KIND_IMAGE, att.kind());
    }

    @Test
    void telegramParsePhotoWithoutCaptionYieldsEmptyText() {
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 1,
                    "from": {"id": 42, "is_bot": false, "first_name": "X"},
                    "chat": {"id": 42, "type": "private"},
                    "date": 1,
                    "photo": [{"file_id": "F", "file_unique_id": "u", "width": 1, "height": 1}]
                  }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg, "photo-only message must still parse (JCLAW-136)");
        assertEquals("", msg.text(), "no synthetic default prompt; empty string for no caption");
        assertEquals(1, msg.attachments().size());
    }

    @Test
    void telegramParseVoiceNote() {
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 1,
                    "from": {"id": 42, "is_bot": false, "first_name": "X"},
                    "chat": {"id": 42, "type": "private"},
                    "date": 1,
                    "voice": {"file_id": "V", "file_unique_id": "uv", "duration": 3, "mime_type": "audio/ogg", "file_size": 3000}
                  }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals(1, msg.attachments().size());
        assertEquals(MessageAttachment.KIND_AUDIO, msg.attachments().getFirst().kind());
    }

    @Test
    void telegramParseAudioWithCaption() {
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 1,
                    "from": {"id": 42, "is_bot": false, "first_name": "X"},
                    "chat": {"id": 42, "type": "private"},
                    "date": 1,
                    "caption": "Transcribe verbatim",
                    "audio": {"file_id": "A", "file_unique_id": "ua", "duration": 5, "mime_type": "audio/mpeg", "file_name": "harvard.wav", "file_size": 3000000}
                  }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals("Transcribe verbatim", msg.text());
        assertEquals(1, msg.attachments().size());
        var att = msg.attachments().getFirst();
        assertEquals(MessageAttachment.KIND_AUDIO, att.kind());
        assertEquals("harvard.wav", att.suggestedFilename());
    }

    @Test
    void telegramParseDocumentWithCaption() {
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 1,
                    "from": {"id": 42, "is_bot": false, "first_name": "X"},
                    "chat": {"id": 42, "type": "private"},
                    "date": 1,
                    "caption": "Summarize this",
                    "document": {"file_id": "D", "file_unique_id": "ud", "mime_type": "application/pdf", "file_name": "report.pdf", "file_size": 1200000}
                  }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals("Summarize this", msg.text());
        assertEquals(MessageAttachment.KIND_FILE,
                msg.attachments().getFirst().kind());
    }

    @Test
    void telegramParseDocumentWithImageMimeClassifiesAsImage() {
        // User attached a PNG via "File" upload (to skip Telegram's JPEG
        // compression) instead of "Photo". We still want the multimodal
        // gate to treat it as an image so vision-capable models see it.
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 1,
                    "from": {"id": 42, "is_bot": false, "first_name": "X"},
                    "chat": {"id": 42, "type": "private"},
                    "date": 1,
                    "document": {"file_id": "D", "file_unique_id": "ud", "mime_type": "image/png", "file_name": "screenshot.png", "file_size": 200000}
                  }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals(MessageAttachment.KIND_IMAGE,
                msg.attachments().getFirst().kind(),
                "document with image/* MIME must classify as IMAGE");
    }

    @Test
    void telegramParseVideo() {
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 1,
                    "from": {"id": 42, "is_bot": false, "first_name": "X"},
                    "chat": {"id": 42, "type": "private"},
                    "date": 1,
                    "caption": "Describe this clip",
                    "video": {"file_id": "V", "file_unique_id": "uv", "duration": 10, "width": 640, "height": 480, "mime_type": "video/mp4", "file_size": 5000000}
                  }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals(MessageAttachment.KIND_FILE,
                msg.attachments().getFirst().kind());
    }

    @Test
    void telegramParseMediaGroupIdPreserved() {
        var json = JsonParser.parseString("""
                {
                  "update_id": 1,
                  "message": {
                    "message_id": 1,
                    "from": {"id": 42, "is_bot": false, "first_name": "X"},
                    "chat": {"id": 42, "type": "private"},
                    "date": 1,
                    "media_group_id": "98765",
                    "caption": "album",
                    "photo": [{"file_id": "F", "file_unique_id": "u", "width": 1, "height": 1}]
                  }
                }
                """).getAsJsonObject();

        var msg = TelegramChannel.parseUpdate(json);
        assertNotNull(msg);
        assertEquals("98765", msg.mediaGroupId(),
                "media_group_id must round-trip so the handler can reassemble albums");
    }

    // === ChannelTransport enum ===

    @Test
    void channelTransportParsesFallbacks() {
        assertEquals(ChannelTransport.POLLING, ChannelTransport.parse(null, ChannelTransport.POLLING));
        assertEquals(ChannelTransport.WEBHOOK, ChannelTransport.parse("", ChannelTransport.WEBHOOK));
        assertEquals(ChannelTransport.POLLING, ChannelTransport.parse("   ", ChannelTransport.POLLING));
        assertEquals(ChannelTransport.POLLING, ChannelTransport.parse("bogus", ChannelTransport.POLLING));
    }

    @Test
    void channelTransportParsesValidValuesCaseInsensitive() {
        assertEquals(ChannelTransport.POLLING, ChannelTransport.parse("POLLING", ChannelTransport.WEBHOOK));
        assertEquals(ChannelTransport.POLLING, ChannelTransport.parse("polling", ChannelTransport.WEBHOOK));
        assertEquals(ChannelTransport.WEBHOOK, ChannelTransport.parse(" WEBHOOK ", ChannelTransport.POLLING));
    }

    // === Telegram bindings (JCLAW-89) ===

    @Test
    void telegramBindingPersistsAndQueriesByToken() {
        var agent = findOrCreateAgent("test-bindings-agent");
        var binding = new TelegramBinding();
        binding.botToken = "tok-" + System.nanoTime();
        binding.agent = agent;
        binding.telegramUserId = "111111";
        binding.transport = ChannelTransport.POLLING;
        binding.enabled = true;
        binding.save();

        var fetched = TelegramBinding.findByBotToken(binding.botToken);
        assertNotNull(fetched);
        assertEquals(binding.id, fetched.id);
        assertEquals("111111", fetched.telegramUserId);
        assertEquals(agent.id, fetched.agent.id);

        binding.delete();
        assertNull(TelegramBinding.findByBotToken(binding.botToken));
    }

    @Test
    void telegramBindingFindAllEnabledIsScopedToEnabled() {
        // Agent uniqueness is enforced at the schema (privacy constraint:
        // agent memory is per-agent, so binding one agent to two users would
        // share memories). Use distinct agents for the two bindings.
        var agentOn = findOrCreateAgent("test-bindings-enabled-on");
        var agentOff = findOrCreateAgent("test-bindings-enabled-off");

        var on = new TelegramBinding();
        on.botToken = "on-" + System.nanoTime();
        on.agent = agentOn;
        on.telegramUserId = "444444";
        on.transport = ChannelTransport.POLLING;
        on.enabled = true;
        on.save();

        var off = new TelegramBinding();
        off.botToken = "off-" + System.nanoTime();
        off.agent = agentOff;
        off.telegramUserId = "555555";
        off.transport = ChannelTransport.POLLING;
        off.enabled = false;
        off.save();

        var enabledIds = TelegramBinding.findAllEnabled().stream()
                .map(b -> b.id)
                .toList();
        assertTrue(enabledIds.contains(on.id));
        assertFalse(enabledIds.contains(off.id));

        on.delete();
        off.delete();
    }

    /**
     * Lookup helper: return a reusable test agent with the given name, creating
     * it if absent. Test agents are plain rows; the LoadTest reserved-name guard
     * doesn't apply here.
     */
    private static Agent findOrCreateAgent(String name) {
        var existing = Agent.findByName(name);
        if (existing != null) return existing;
        var a = new Agent();
        a.name = name;
        a.modelProvider = "test-provider";
        a.modelId = "test-model";
        a.enabled = true;
        a.save();
        return a;
    }

    // === ChannelConfig cache-miss from non-request threads ===

    @Test
    void channelConfigFindByTypeSurvivesCacheMissFromBackgroundThread() throws Exception {
        // Regression for the JPA "No active EntityManager" error seen in polling
        // flows after the 60s cache TTL expired: findByType must work from a
        // thread without a request-level transaction (SDK executor threads,
        // virtual threads spawned from webhook controllers).
        ChannelConfig.evictAllCache();

        var thrown = new AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            try {
                // Not inside a transaction — the wrapper in findByType must
                // establish one on our behalf. Null result is fine; no throw.
                ChannelConfig.findByType("nonexistent-channel-for-test");
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        thread.start();
        thread.join(5_000);

        assertNull(thrown.get(), () -> "findByType threw from a background thread: "
                + (thrown.get() == null ? "" : thrown.get().getMessage()));
    }

    // === Channel.sendWithRetry ===

    @Test
    void channelSendWithRetryHonorsRetryAfterFromSendResult() {
        var channel = new Channel() {
            int attempts = 0;
            @Override public String channelName() { return "test"; }
            @Override public SendResult trySend(String peer, String text) {
                if (++attempts == 1) return SendResult.rateLimited(2000L);
                return SendResult.OK;
            }
        };

        long start = System.currentTimeMillis();
        assertTrue(channel.sendWithRetry("peer", "hello"));
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed >= 1800 && elapsed < 4000,
                () -> "Expected ~2s sleep from rate-limit hint, got " + elapsed + "ms");
    }

    @Test
    void channelSendWithRetryUsesDefaultWhenSendResultHasNoHint() {
        var channel = new Channel() {
            int attempts = 0;
            @Override public String channelName() { return "test"; }
            @Override public SendResult trySend(String peer, String text) {
                if (++attempts == 1) return SendResult.FAILED;
                return SendResult.OK;
            }
        };
        long start = System.currentTimeMillis();
        assertTrue(channel.sendWithRetry("peer", "hello"));
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed >= 800 && elapsed < 2500,
                () -> "Expected ~1s sleep (default), got " + elapsed + "ms");
    }

    @Test
    void channelSendWithRetryReturnsFalseWhenBothAttemptsFail() {
        var channel = new Channel() {
            @Override public String channelName() { return "test"; }
            @Override public SendResult trySend(String peer, String text) {
                return SendResult.FAILED;
            }
        };
        assertFalse(channel.sendWithRetry("peer", "hello"));
    }

    /** A platform-rule refusal (WhatsApp's 24-hour window) fails identically on a resend. */
    @Test
    void channelSendWithRetryDoesNotRetryARejection() {
        var channel = new Channel() {
            int attempts = 0;
            @Override public String channelName() { return "test"; }
            @Override public SendResult trySend(String peer, String text) {
                attempts++;
                return SendResult.REJECTED;
            }
        };
        assertFalse(channel.sendWithRetry("peer", "hello"));
        assertEquals(1, channel.attempts, "a rejection must not be retried");
    }

    /** The wait was once get(delay + 5 s), which reported a slow retry that then succeeded as a failure. */
    @Test
    void channelSendWithRetryReportsASlowRetryThatSucceeds() {
        var channel = new Channel() {
            int attempts = 0;
            @Override public String channelName() { return "test"; }
            @Override public SendResult trySend(String peer, String text) {
                if (++attempts == 1) return SendResult.rateLimited(1L);
                try {
                    // Real time, not a latch: the retry must outlast the 5 s the old timed wait gave it.
                    SimulatedDelay.of(5_500L);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return SendResult.OK;
            }
        };
        assertTrue(channel.sendWithRetry("peer", "hello"), "a retry slower than 5 s that succeeds is delivered");
    }

    @Test
    void channelSendWithRetryRunsRetryOnSchedulerThreadNotCaller() {
        // Regression: the original implementation called Thread.sleep on the
        // caller's thread. Under virtual-thread dispatch, that pinned the
        // carrier per JDK-8373224. The fix routes the delay through a
        // platform-thread scheduler (RetryScheduler), so the second trySend
        // must run on the scheduler thread, not the caller.
        var firstAttemptThread = new AtomicReference<String>();
        var secondAttemptThread = new AtomicReference<String>();
        var channel = new Channel() {
            int attempts = 0;
            @Override public String channelName() { return "test"; }
            @Override public SendResult trySend(String peer, String text) {
                var name = Thread.currentThread().getName();
                if (++attempts == 1) {
                    firstAttemptThread.set(name);
                    return SendResult.FAILED;
                }
                secondAttemptThread.set(name);
                return SendResult.OK;
            }
        };

        long start = System.currentTimeMillis();
        assertTrue(channel.sendWithRetry("peer", "hello"));
        long elapsed = System.currentTimeMillis() - start;

        // Default delay is 1s when no retry-after hint is present.
        assertTrue(elapsed >= 800 && elapsed < 2500,
                () -> "Expected ~1s scheduled delay, got " + elapsed + "ms");
        assertNotNull(firstAttemptThread.get());
        assertNotNull(secondAttemptThread.get());
        assertNotEquals(firstAttemptThread.get(), secondAttemptThread.get(),
                "Retry must run on the platform-thread scheduler, not the caller's thread");
        assertEquals("jclaw-retry-scheduler", secondAttemptThread.get(),
                "Retry must run on the named platform-thread scheduler");
    }

    // === Slack ===

    @Test
    void slackVerifyValidSignature() throws Exception {
        var secret = "test_signing_secret";
        var timestamp = String.valueOf(Instant.now().getEpochSecond());
        var body = """
                {"type":"event_callback","event":{"type":"message","text":"hello"}}
                """;

        var baseString = "v0:%s:%s".formatted(timestamp, body);
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var hash = mac.doFinal(baseString.getBytes(StandardCharsets.UTF_8));
        var signature = "v0=" + HexFormat.of().formatHex(hash);

        assertTrue(SlackChannel.verifySignature(secret, timestamp, body, signature));
    }

    @Test
    void slackRejectInvalidSignature() {
        assertFalse(SlackChannel.verifySignature("secret",
                String.valueOf(Instant.now().getEpochSecond()),
                "body", "v0=invalid_signature"));
    }

    @Test
    void slackRejectReplayAttack() throws Exception {
        var secret = "test_secret";
        var oldTimestamp = String.valueOf(Instant.now().getEpochSecond() - 600); // 10 min ago
        var body = "test";
        var baseString = "v0:%s:%s".formatted(oldTimestamp, body);
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var hash = mac.doFinal(baseString.getBytes(StandardCharsets.UTF_8));
        var signature = "v0=" + HexFormat.of().formatHex(hash);

        assertFalse(SlackChannel.verifySignature(secret, oldTimestamp, body, signature));
    }

    @Test
    void slackParseMessageEvent() {
        var json = JsonParser.parseString("""
                {
                    "type": "event_callback",
                    "event": {
                        "type": "message",
                        "channel": "C01234567",
                        "user": "U99999",
                        "text": "Hello from Slack"
                    }
                }
                """).getAsJsonObject();

        var msg = SlackChannel.parseEvent(json, null);
        assertNotNull(msg);
        assertEquals("C01234567", msg.channelId());
        assertEquals("U99999", msg.userId());
        assertEquals("Hello from Slack", msg.text());
    }

    @Test
    void slackIgnoreBotMessage() {
        var json = JsonParser.parseString("""
                {
                    "type": "event_callback",
                    "event": {
                        "type": "message",
                        "channel": "C01234567",
                        "bot_id": "B12345",
                        "text": "Bot message"
                    }
                }
                """).getAsJsonObject();

        var msg = SlackChannel.parseEvent(json, null);
        assertNull(msg);
    }

    @Test
    void slackIgnoreSubtypeMessage() {
        var json = JsonParser.parseString("""
                {
                    "type": "event_callback",
                    "event": {
                        "type": "message",
                        "subtype": "message_changed",
                        "channel": "C01234567",
                        "text": "edited"
                    }
                }
                """).getAsJsonObject();

        var msg = SlackChannel.parseEvent(json, null);
        assertNull(msg);
    }

    @Test
    void slackFileShareSubtypeIsAdmittedWithFiles() {
        // JCLAW-344: the file_share subtype carries inbound files and must NOT be
        // dropped (unlike message_changed above). Its files[] are extracted.
        var json = JsonParser.parseString("""
                {
                    "type": "event_callback",
                    "event": {
                        "type": "message",
                        "subtype": "file_share",
                        "channel": "C01234567",
                        "user": "U99999",
                        "text": "here is a pic",
                        "files": [
                            {"id": "F1", "name": "pic.png", "mimetype": "image/png",
                             "size": 1234, "url_private_download": "https://files.slack.com/files-pri/T/F1/pic.png"}
                        ]
                    }
                }
                """).getAsJsonObject();

        var msg = SlackChannel.parseEvent(json, null);
        assertNotNull(msg, "file_share must be admitted, not dropped");
        assertEquals(1, msg.files().size());
        var f = msg.files().getFirst();
        assertEquals("https://files.slack.com/files-pri/T/F1/pic.png", f.urlPrivateDownload());
        assertEquals("pic.png", f.name());
        assertEquals("image/png", f.mimeType());
        assertEquals(1234L, f.sizeBytes());
    }

    @Test
    void slackParseEventExtractsFilesFromPlainMessage() {
        // A plain message (no subtype) can also carry files[]; they're extracted,
        // and slack_audio's subtype rides along for the downloader's MIME remap.
        var json = JsonParser.parseString("""
                {
                    "type": "event_callback",
                    "event": {
                        "type": "message",
                        "channel": "C01234567",
                        "user": "U99999",
                        "text": "",
                        "files": [
                            {"id": "F2", "name": "voice.mp4", "mimetype": "video/mp4",
                             "subtype": "slack_audio", "size": 500,
                             "url_private_download": "https://files.slack.com/files-pri/T/F2/voice.mp4"}
                        ]
                    }
                }
                """).getAsJsonObject();

        var msg = SlackChannel.parseEvent(json, null);
        assertNotNull(msg);
        assertEquals(1, msg.files().size());
        assertEquals("slack_audio", msg.files().getFirst().subtype());
    }

    @Test
    void slackParseEventThreadTsNullWhenTopLevel() {
        var json = JsonParser.parseString("""
                {
                    "type": "event_callback",
                    "event": {
                        "type": "message",
                        "channel": "C01234567",
                        "user": "U99999",
                        "text": "top-level"
                    }
                }
                """).getAsJsonObject();

        var msg = SlackChannel.parseEvent(json, null);
        assertNotNull(msg);
        assertNull(msg.threadTs());
    }

    @Test
    void slackPostRequestSetsMrkdwnAndThreadTs() {
        var req = SlackChannel.postRequest("C0", "hello", "1700000000.000100");
        assertEquals("C0", req.getChannel());
        assertEquals("hello", req.getText());
        assertTrue(req.isMrkdwn(), "agent output must be sent with mrkdwn:true");
        assertEquals("1700000000.000100", req.getThreadTs());
    }

    @Test
    void slackPostRequestOmitsThreadTsWhenNull() {
        var req = SlackChannel.postRequest("C0", "hi", null);
        assertTrue(req.isMrkdwn());
        assertNull(req.getThreadTs(), "no thread_ts → reply posts at channel level");
    }

    // === WhatsApp ===

    @Test
    void whatsappVerifyValidSignature() throws Exception {
        var secret = "test_app_secret";
        var body = """
                {"object":"whatsapp_business_account","entry":[]}
                """;
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var hash = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        var signature = "sha256=" + HexFormat.of().formatHex(hash);

        assertTrue(WhatsAppChannel.verifySignature(secret, body, signature));
    }

    @Test
    void whatsappRejectInvalidSignature() {
        assertFalse(WhatsAppChannel.verifySignature("secret", "body", "sha256=invalid"));
    }

    // === JCLAW-16: platform signature verification edge cases ===

    @Test
    void slackRejectMissingPrefix() {
        // Slack spec requires "v0=" prefix; a raw hex digest without it must fail.
        assertFalse(SlackChannel.verifySignature("secret",
                String.valueOf(Instant.now().getEpochSecond()),
                "body", "abcdef0123456789"));
    }

    @Test
    void slackRejectNullInputs() {
        var ts = String.valueOf(Instant.now().getEpochSecond());
        assertFalse(SlackChannel.verifySignature(null, ts, "body", "v0=abcd"));
        assertFalse(SlackChannel.verifySignature("secret", null, "body", "v0=abcd"));
        assertFalse(SlackChannel.verifySignature("secret", ts, "body", null));
    }

    @Test
    void slackRejectTamperedByte() throws Exception {
        // Flip one hex nibble in a valid signature — constant-time compare
        // must still return false.
        var secret = "test_signing_secret";
        var ts = String.valueOf(Instant.now().getEpochSecond());
        var body = "{\"ok\":1}";
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var hash = mac.doFinal("v0:%s:%s".formatted(ts, body).getBytes(StandardCharsets.UTF_8));
        var hex = HexFormat.of().formatHex(hash);
        var tampered = "v0=" + flipFirstHexNibble(hex);
        assertFalse(SlackChannel.verifySignature(secret, ts, body, tampered));
    }

    @Test
    void whatsappRejectNullAppSecret() {
        // Controller guards against null appSecret, but the verify helper must
        // also reject it defensively so no future caller can bypass.
        assertFalse(WhatsAppChannel.verifySignature(null, "body", "sha256=abcd"));
    }

    @Test
    void whatsappRejectsAValidDigestUnderAnotherPrefix() throws Exception {
        var secret = "test_app_secret";
        var body = "{\"entry\":[]}";
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var hex = HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        assertTrue(WhatsAppChannel.verifySignature(secret, body, "sha256=" + hex));
        assertFalse(WhatsAppChannel.verifySignature(secret, body, "sha512=" + hex),
                "Meta signs as sha256=; the right digest under another 7-character prefix must not verify");
    }

    @Test
    void whatsappRejectTamperedByte() throws Exception {
        var secret = "test_app_secret";
        var body = "{\"entry\":[]}";
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var hash = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        var hex = HexFormat.of().formatHex(hash);
        var tampered = "sha256=" + flipFirstHexNibble(hex);
        assertFalse(WhatsAppChannel.verifySignature(secret, body, tampered));
    }

    private static String flipFirstHexNibble(String hex) {
        var first = hex.charAt(0);
        var flipped = first == '0' ? '1' : '0';
        return flipped + hex.substring(1);
    }

    // === Telegram forToken caching (Phase 3) ===

    @Test
    void telegramForTokenReturnsCachedInstancePerToken() {
        // The token → instance cache is load-bearing: OkHttpTelegramClient owns
        // a dispatcher thread pool, so new instances leak threads if the cache
        // misses. Same token must return the same instance.
        var tokenA = "123456:test-token-A-" + System.nanoTime();
        var tokenB = "123456:test-token-B-" + System.nanoTime();
        try {
            var first = TelegramChannel.forToken(tokenA);
            var second = TelegramChannel.forToken(tokenA);
            var otherToken = TelegramChannel.forToken(tokenB);
            assertSame(first, second, "same token must map to the same instance");
            assertNotSame(first, otherToken, "different tokens must map to different instances");
        } finally {
            TelegramChannel.evictToken(tokenA);
            TelegramChannel.evictToken(tokenB);
        }
    }

    @Test
    void telegramForTokenRejectsNullAndBlank() {
        assertThrows(IllegalArgumentException.class,
                () -> TelegramChannel.forToken(null));
        assertThrows(IllegalArgumentException.class,
                () -> TelegramChannel.forToken(""));
        assertThrows(IllegalArgumentException.class,
                () -> TelegramChannel.forToken("   "));
    }

    @Test
    void telegramEvictTokenAllowsRebuildOnNextFetch() {
        // Critical for token rotation: after evict, the next forToken call must
        // hand back a fresh instance (the old OkHttpTelegramClient would still
        // hold stale bearer auth).
        var token = "evict-test-" + System.nanoTime();
        var first = TelegramChannel.forToken(token);
        TelegramChannel.evictToken(token);
        var second = TelegramChannel.forToken(token);
        assertNotSame(first, second, "evict + refetch must yield a new instance");
        TelegramChannel.evictToken(token);
    }

    @Test
    void telegramEvictTokenIgnoresNull() {
        // Defensive: the binding-delete path calls evictToken unconditionally.
        // A null bot token (misconfigured binding) must not throw.
        Assertions.assertDoesNotThrow(() -> TelegramChannel.evictToken(null));
    }

    // === ChannelRegistry generic dispatch (JCLAW-141) ===

    @Test
    void channelRegistryResolvesWebToWebChannel() {
        // JCLAW-141: WEB is no longer a null branch — it resolves to a real
        // WebChannel whose sends are no-ops (replies are DB-persisted), so
        // dispatch needs no special-casing. No agent/binding lookup needed.
        var web = ChannelRegistry.forChannel("web", null, "admin");
        assertNotNull(web);
        assertInstanceOf(WebChannel.class, web);
        assertEquals("web", web.channelName());
    }

    @Test
    void channelRegistryReturnsNullForTelegramWithoutAnEnabledBinding() {
        // TELEGRAM needs a per-binding bot token; with no enabled binding for
        // (agent, peerId) the registry returns null so the caller drops the
        // dispatch — the same effect the old resolve()==null branch had, but
        // now resolved through the binding lookup instead of a hardcoded null.
        var tg = ChannelRegistry.forChannel("telegram", null, "no-such-user");
        assertNull(tg);
    }

    @Test
    void channelRegistryReturnsNullForSlackWithoutAnEnabledBinding() {
        // SLACK is per-agent-binding now (JCLAW-441), like Telegram: with no
        // enabled binding the registry returns null so the caller drops the
        // dispatch. A null agent (queue-dispatch without agent context) can't
        // resolve a bot token either, so it's null too.
        var slack = ChannelRegistry.forChannel("slack", null, "C-chan");
        assertNull(slack);
    }

    @Test
    void aDisabledSlackBindingResolvesNoChannel() {
        var agent = AgentService.create("channel-registry-slack", "openrouter", "gpt-4.1", null, null, false);
        var binding = new SlackBinding();
        binding.agent = agent;
        binding.botToken = "xox" + "b-channel-registry";
        binding.signingSecret = "sec";
        binding.enabled = true;
        binding.save();
        assertInstanceOf(SlackChannel.class, ChannelRegistry.forChannel("slack", agent, "C1"));

        binding.enabled = false;
        binding.save();
        assertNull(ChannelRegistry.forChannel("slack", agent, "C1"),
                "a disabled binding must resolve no channel, so a queued reply is dropped rather than sent");
    }

    @Test
    void channelRegistryResolvesConcreteChannelForWhatsApp() {
        // WhatsApp's Cloud API token is workspace-scoped (not per-agent), so the
        // registry yields a concrete stateless adapter without a binding lookup.
        var whatsapp = ChannelRegistry.forChannel("whatsapp", null, "12025550000");
        assertInstanceOf(WhatsAppChannel.class, whatsapp);
    }

    @Test
    void channelRegistryForConversationResolvesFromTheConversationRow() {
        // forConversation pulls (channelType, agent, peerId) off the row and
        // delegates to the same resolution as forChannel; a web conversation
        // yields a WebChannel without needing an agent/binding.
        var convo = new Conversation();
        convo.channelType = "web";
        convo.peerId = "admin";
        var ch = ChannelRegistry.forConversation(convo);
        assertInstanceOf(WebChannel.class, ch);
        // Null conversation is a safe null (callers drop the dispatch).
        assertNull(ChannelRegistry.forConversation(null));
    }

    @Test
    void channelRegistryReturnsNullForUnknownChannelType() {
        // Unknown wire value → no Channel; caller drops the dispatch rather
        // than throwing (mirrors ChannelType.fromValue returning null).
        assertNull(ChannelRegistry.forChannel("discord", null, "x"));
        assertNull(ChannelRegistry.forChannel(null, null, "x"));
    }

    // === Channel interface send methods (JCLAW-141) ===

    @Test
    void webChannelSendsAreNoOpSuccesses() {
        // WebChannel has no outbound transport (replies are DB-persisted), so
        // every generic send reports OK without touching any wire.
        var web = new WebChannel();
        assertTrue(web.sendText("admin", "hi").ok(),
                "web sendText is a DB-backed no-op success");
        assertTrue(web.sendText("admin", "hi", null).ok(),
                "web agent-aware sendText is a no-op success");
        assertTrue(web.sendPhoto("admin", null, "cap").ok(),
                "web sendPhoto is a no-op success");
        assertTrue(web.sendDocument("admin", null, null).ok(),
                "web sendDocument is a no-op success");
    }

    @Test
    void slackHasNoNativeFileSend() {
        var slack = new SlackChannel();
        assertFalse(slack.sendPhoto("C-x", null, null).ok(),
                "Slack has no native photo send");
        assertFalse(slack.sendDocument("C-x", null, null).ok(),
                "Slack has no native document send");
    }
}
