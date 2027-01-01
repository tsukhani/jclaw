import channels.TelegramChannel;
import channels.TelegramStreamingSink;
import channels.TelegramStreamingSinkTestHooks;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmProvider;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.Fixtures;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.LlmErrorTemplates;

import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;

/**
 * Wire-format integration tests for TelegramStreamingSink using the embedded
 * {@link MockTelegramServer} (JCLAW-96). Complements
 * {@code TelegramStreamingSinkTest}, which stays focused on pure-logic unit
 * coverage (regex classifiers, state transitions, rate-limit semantics).
 *
 * <p>The tests here prove that what we ASSERT about the sink's behavior is
 * actually what HAPPENS on the wire — catching the class of bugs that
 * reflection-based unit tests miss, the same class that surfaced three
 * times in JCLAW-104's prod smoke testing.
 *
 * <p>Each test installs a fresh {@code MockTelegramServer}, points the
 * {@link TelegramChannel} cache at it via
 * {@link TelegramChannel#installForTest}, runs the sink behavior under
 * test, and inspects {@code server.requests()} to verify wire-format
 * outcomes. {@code @AfterEach} tears down both the server and the cache
 * entry so tests are independent.
 */
class MockTelegramSinkIntegrationTest extends TransactionalUnitTest {

    private static final String BOT_TOKEN = "mock-bot-token";
    private static final String CHAT_ID = "12345";

    private MockTelegramServer server;
    private Agent agent;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        server = new MockTelegramServer();
        server.start();
        TelegramChannel.installForTest(BOT_TOKEN, server.telegramUrl());
        agent = AgentService.create("sink-integration-agent", "openrouter", "gpt-4.1");
    }

    @AfterEach
    void teardown() {
        if (server != null) server.close();
        TelegramChannel.clearForTest(BOT_TOKEN);
    }

    // ==================== Sanity: infrastructure wiring ====================

    @Test
    void mockServerReceivesSendMessageWhenChannelTargetsIt() {
        boolean ok = TelegramChannel.forToken(BOT_TOKEN).sendText(CHAT_ID, "ping").ok();
        assertTrue(ok, "sendText should succeed against the default-ok mock");
        assertEquals(1, server.countRequests("sendMessage"),
                "exactly one sendMessage request should have landed on the mock server");
    }

    // ==================== Gap 1: re-entrance guard (necessary-AND-sufficient) ====================
    //
    // Only the wire shows the guard preventing the network call (JCLAW-96): asserting unchanged state after
    // planting flushInFlight passes with or without it, since the HTTP exception path leaves the same state.

    @Test
    void editInPlaceReentranceGuardPreventsSecondSendMessage() throws Exception {
        // EDIT_IN_PLACE variant: first flush sends a placeholder sendMessage;
        // while that's mid-HTTP, a second flush attempt must short-circuit.
        // Without the guard we'd see 2 sendMessages (both as placeholders,
        // because messageId isn't set until the first response lands).
        var release = new CountDownLatch(1);
        server.holdNext("sendMessage", release);
        // chatType=null selects EDIT_IN_PLACE.
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 1L, null);
        pokePending(sink, "placeholder text");

        var t1 = Thread.ofVirtual().start(() -> TelegramStreamingSinkTestHooks.flush(sink));
        try {
            // The first flush's sendMessage is on the wire and held there, so the second starts mid-HTTP.
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, server.countRequests("sendMessage")));
            var t2 = Thread.ofVirtual().start(() -> TelegramStreamingSinkTestHooks.flush(sink));
            t2.join(2000);
        } finally {
            release.countDown();
        }
        t1.join(2000);

        assertEquals(1, server.countRequests("sendMessage"),
                "re-entrance guard must prevent the second EDIT_IN_PLACE flush from sending; "
                        + "requests=" + server.requests());
    }

    // ==================== Gap 3: cross-sink parallelism timing ====================

    @Test
    void tenConcurrentSinksDoNotSerialize() {
        // JCLAW-95 AC3: 10 sinks each with one update(), mock delays each sendMessage by 200ms. Parallel → ~200ms
        // total. Serialized → ~2000ms. Assert under 500ms (generous epsilon for CI jitter).
        //
        // update() alone schedules the flush (wait=0, since lastSentAt=0 on a fresh sink) on a virtual thread per
        // sink: that is the production parallel path. Do not also invoke flush() by reflection: when the scheduled
        // flush took the per-sink lock first, the manual thread short-circuited on the re-entrance guard and the
        // assertion ran while the scheduled flushes were still mid-HTTP (count=0). Poll the wire count instead.
        server.delay(200);

        int n = 10;
        var sinks = new TelegramStreamingSink[n];
        IntStream.range(0, n).forEach(i -> {
            // Each sink gets its own conversationId so they don't share
            // ConversationQueue locks. chatType=null selects EDIT_IN_PLACE.
            sinks[i] = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent,
                    (long) (100 + i), null);
        });

        long start = System.currentTimeMillis();
        IntStream.range(0, n).forEach(i -> sinks[i].update("payload " + i));

        AwaitFixture.await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertEquals(n,
                server.countRequests("sendMessage"), "each sink should fire exactly one sendMessage placeholder"));
        long elapsedMs = System.currentTimeMillis() - start;

        assertTrue(elapsedMs < 500,
                "10 sinks @ 200ms/flush should complete in ~200ms total (parallel), "
                        + "not ~2000ms (serialized). actual=" + elapsedMs + "ms");
    }

    // ==================== Gap 4: adaptive 429 throttle ratchet (wire-level) ====================

    @Test
    void throttleRatchetsUpOnMockTelegram429() {
        // Mock returns 429 with retry_after=1 on every sendMessage. The real flush path catches
        // TelegramApiRequestException and invokes recordFlushFailure which ratchets currentThrottleMs. This proves
        // the SDK's exception shape is what the classifier expects.
        server.respondWith("sendMessage", 429,
                "{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests\","
                        + "\"parameters\":{\"retry_after\":1}}");

        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 2L, null);
        assertEquals(250L, TelegramStreamingSinkTestHooks.currentThrottleMs(sink), "fresh sink at floor");


        // Drive four flushes. The ratchet progresses 250 → 500 → 750 → 1000
        // → 1000 (capped). We pokePending before each call so there's
        // something to flush.
        long[] expected = { 500, 750, 1000, 1000 };
        IntStream.range(0, 4).forEach(i -> {
            pokePending(sink, "payload " + i);
            TelegramStreamingSinkTestHooks.flush(sink);
            assertEquals(expected[i], TelegramStreamingSinkTestHooks.currentThrottleMs(sink),
                    "after 429 #" + (i + 1) + " the ratchet should be at " + expected[i] + "ms");
        });
    }

    // ==================== Gap 6: planner-dedupe sendPhoto count ====================

    @Test
    void duplicateImageReferencesResultInOneSendPhoto() {
        // Seed a workspace file so TelegramOutboundPlanner can resolve the URL.
        AgentService.writeWorkspaceFile(agent.name, "screenshot-42.png", "png-bytes");
        String url = "/api/agents/" + agent.id + "/files/screenshot-42.png";

        // sendMessage via TelegramChannel (bypassing the sink) exercises
        // TelegramOutboundPlanner end-to-end. Content references the same
        // file twice — once as image, once as plain link — exactly the
        // smoke-test bug JCLAW-104's dedupe fixed.
        String content = "![Screenshot](" + url + ")\n\nHere is the page.\n\n[screenshot](" + url + ")";
        boolean ok = TelegramChannel.forToken(BOT_TOKEN).sendText(CHAT_ID, content, agent).ok();

        assertTrue(ok, "send should succeed");
        assertEquals(1, server.countRequests("sendPhoto"),
                "planner must dedupe the two references to one sendPhoto; requests="
                        + server.requests());
    }

    // ============ Out-of-band generated-media delivery (generate_image et al.) ============
    //
    // A tool-generated attachment (generate_image's image, diarize_audio's voice
    // clip, a finished generate_video clip) is persisted out-of-band, and the
    // generating tool tells the model NOT to link it in prose — a fabricated URL
    // would render as a broken link on the web transport. So the outbound planner
    // never sees a workspace-file link and, pre-fix, the media was silently
    // dropped on Telegram while the web UI still rendered it from the DB/SSE. The
    // runner now hands the sink the attachment uuids via collectGeneratedAttachments;
    // seal must resolve each persisted file and upload it as the native media type
    // its extension implies — independent of the reply text.

    /** A seeded generated attachment: the conversation it lives in + its uuid handle. */
    record Seed(Long conversationId, String uuid) {}

    /** Persist a generated attachment (DB row + on-disk bytes) on a fresh assistant turn. */
    private Seed seedGeneratedAttachment(byte[] bytes, String mime, String displayName) {
        return Tx.run(() -> {
            var conv = ConversationService.findOrCreate(agent, "telegram", CHAT_ID);
            var msg = ConversationService.appendAssistantMessage(conv, null, "[]");
            var att = AttachmentService.persistGeneratedAttachment(agent, msg, bytes, mime, "{}", displayName);
            return new Seed(conv.id, att.uuid);
        });
    }

    @Test
    void generatedImageIsUploadedAsPhotoAtSeal() {
        var seed = seedGeneratedAttachment(new byte[]{(byte) 0x89, 'P', 'N', 'G'}, "image/png", "sunrise.png");

        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, seed.conversationId(), "private");
        sink.collectGeneratedAttachments(List.of(seed.uuid()));
        sink.seal("There you go — a daytime view.");

        assertEquals(1, server.countRequests("sendPhoto"),
                "the out-of-band generated image must be uploaded as a Telegram photo; requests="
                        + server.requests());
    }

    @Test
    void generatedVoiceClipRoutesToSendVoiceNotPhoto() {
        var seed = seedGeneratedAttachment(new byte[]{'O', 'g', 'g', 'S'}, "audio/ogg", "speaker-1.ogg");

        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, seed.conversationId(), "private");
        sink.collectGeneratedAttachments(List.of(seed.uuid()));
        sink.seal("Here are the separated speakers.");

        assertEquals(1, server.countRequests("sendVoice"),
                "a generated .ogg clip must route to sendVoice by extension; requests=" + server.requests());
        assertEquals(0, server.countRequests("sendPhoto"), "a voice clip must not go out as a photo");
        // Stored as <uuid>.png, since the store knows no audio type: the name sent is the tool's.
        var voice = server.requests().stream().filter(r -> r.method().equalsIgnoreCase("sendVoice")).findFirst().orElseThrow();
        assertTrue(voice.body().contains("filename=\"speaker-1.ogg\""), voice.body());
    }

    @Test
    void turnWithoutGeneratedMediaSendsNoPhoto() {
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 77L, "private");
        sink.seal("Just a text reply.");

        assertEquals(0, server.countRequests("sendPhoto"),
                "a turn that produced no generated attachment must not upload any media");
    }

    // ==================== Gap 7: delivery-failure notifier (JCLAW-106) ====================

    @Test
    void deliveryFailureTriggersFollowUpNotifier() {
        // JCLAW-106 integration coverage: when the final sendMessage fails
        // through all retries, the sink fires a follow-up "please try
        // again" message. Mock returns 500 on sendMessage so Channel.sendWithRetry
        // exhausts its two attempts and returns false.
        server.respondWith("sendMessage", 500,
                "{\"ok\":false,\"error_code\":500,\"description\":\"internal server error\"}");
        TelegramStreamingSinkTestHooks.clearNotifierRateLimiter();

        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 4L, "private");
        sink.seal("final content");

        // The notifier's body should contain the user-facing retry message.
        // Match on a substring that survives markdown-to-HTML formatting
        // (TelegramMarkdownFormatter converts straight apostrophes to curly
        // ones, so "couldn't" on the wire is "couldn\u2019t").
        long notifierBodyCount = server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .filter(r -> r.body().contains("deliver it to this chat")
                        && r.body().contains("Please try again"))
                .count();
        assertTrue(notifierBodyCount >= 1,
                "notifier body should land at least once; actual bodies: "
                        + server.requests().stream()
                                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                                .map(MockTelegramServer.RecordedRequest::body)
                                .toList());
    }

    @Test
    void secondDeliveryFailureWithin60sDoesNotRefireNotifier() {
        // JCLAW-106 AC6 second half (wire-level): the rate limiter holds
        // across actual failed seal() calls, not just the unit-test
        // invocations of tryFireNotifier. Two seals back-to-back on the
        // same conversationId must produce no additional notifier bodies
        // beyond what the first seal generated.
        //
        // Note: Channel.sendWithRetry retries once on failure, so a single
        // notifier invocation produces two mock hits with the same body.
        // That's fine — we assert the rate limit by delta, not absolute count:
        // the count of notifier bodies after the second seal must equal the
        // count after the first, proving the second seal's notifier was
        // suppressed.
        server.respondWith("sendMessage", 500,
                "{\"ok\":false,\"error_code\":500,\"description\":\"internal server error\"}");
        TelegramStreamingSinkTestHooks.clearNotifierRateLimiter();

        long convId = 5L;
        new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, convId, "private")
                .seal("first attempt");
        long countAfterFirst = countNotifierBodies(server);
        assertTrue(countAfterFirst >= 1,
                "first seal must fire the notifier at least once; saw " + countAfterFirst);

        new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, convId, "private")
                .seal("second attempt");
        long countAfterBoth = countNotifierBodies(server);

        assertEquals(countAfterFirst, countAfterBoth,
                "rate limiter must suppress the second notifier within 60s; "
                        + "after first=" + countAfterFirst
                        + ", after both=" + countAfterBoth);
    }

    private static long countNotifierBodies(MockTelegramServer server) {
        return server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .filter(r -> r.body().contains("deliver it to this chat"))
                .count();
    }

    // ==================== Helpers ====================

    /**
     * Poke the sink's pending buffer directly via reflection. Skips
     * {@link TelegramStreamingSink#update(String)} on purpose: update()
     * schedules a virtual-thread flush via the static scheduler, which
     * then races with the test's direct {@code TelegramStreamingSinkTestHooks.flush(sink)}
     * call. When the scheduler-side flush wins the race for the
     * {@code flushInFlight} re-entrance guard, the test's direct invoke
     * returns early and that iteration's expected ratchet step never
     * fires — surfacing as a flaky "expected 750 but was 500" failure
     * on the {@code throttleRatchetsUpOnMockTelegram429} test under CI
     * load. Mutating the {@code pending} StringBuilder directly bypasses
     * scheduling, so the test's manual flush is the only flush in
     * flight.
     */
    private static void pokePending(TelegramStreamingSink sink, String text) {
        TelegramStreamingSinkTestHooks.appendPending(sink, text);
    }

    // ==================== JCLAW-325: residual coverage ====================

    @Test
    void sealHappyPathEditsPlaceholderToFinalHtml() {
        // Drives the EDIT_IN_PLACE happy path in seal(): a flush set
        // messageId, the final response fits the cap, no media refs, so
        // seal calls editMessage with html=true. One placeholder
        // sendMessage + one final editMessageText must land on the wire.
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 7L, "private");

        // Force a placeholder by directly running flush after poking pending.
        pokePending(sink, "live preview tokens");
        TelegramStreamingSinkTestHooks.flush(sink);

        assertNotNull(TelegramStreamingSinkTestHooks.messageId(sink),
                "first flush must set messageId from the mock placeholder response");
        var placeholderCount = (int) server.countRequests("sendMessage");
        assertTrue(placeholderCount >= 1, "placeholder sendMessage must have landed");

        // Seal with plain text well under the cap — editMessage path.
        sink.seal("This is the **final** response.");

        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink));
        assertTrue(server.countRequests("editMessageText") >= 1,
                "seal must dispatch one editMessageText to swap to HTML");
    }

    @Test
    void sealWithMediaReferencesDeletesPlaceholderAndRoutesThroughPlanner() {
        // Drives messageId != null + containsMediaOrFileRefs
        // → delete placeholder then route via planner. Seed a workspace file
        // so the planner has something concrete to dispatch as a photo.
        AgentService.writeWorkspaceFile(agent.name, "scrn-325.png", "png-bytes");
        String url = "/api/agents/" + agent.id + "/files/scrn-325.png";

        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 8L, "private");
        pokePending(sink, "preview text");
        TelegramStreamingSinkTestHooks.flush(sink);
        assertNotNull(TelegramStreamingSinkTestHooks.messageId(sink),
                "placeholder must be sent before the media-bearing seal");

        // Final response carries an image markdown — needsPlanner = true.
        sink.seal("Here is the screenshot:\n\n![Screenshot](" + url + ")\n\nDone.");

        assertTrue(server.countRequests("deleteMessage") >= 1,
                "media-bearing seal must delete the live placeholder");
        assertTrue(server.countRequests("sendPhoto") >= 1,
                "planner must dispatch a sendPhoto for the workspace image");
    }

    /** A turn whose text streamed into a placeholder before it ended as {@code finalResponse}. */
    private void sealStreamed(String finalResponse) {
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 9L, "private");
        pokePending(sink, "preview text");
        TelegramStreamingSinkTestHooks.flush(sink);
        assertNotNull(TelegramStreamingSinkTestHooks.messageId(sink), "the reply streamed into a placeholder");
        sink.seal(finalResponse);
    }

    private void assertUploadedOnce(String fileName) {
        assertEquals(1, server.countRequests("deleteMessage"), "the placeholder goes: " + server.requests());
        assertEquals(1, server.countRequests("sendDocument"), "the file is uploaded: " + server.requests());
        var upload = server.requests().stream().filter(r -> r.method().equalsIgnoreCase("sendDocument")).findFirst().orElseThrow();
        assertTrue(upload.body().contains("filename=\"" + fileName + "\""), upload.body());
    }

    private void assertEditedInPlace() {
        assertEquals(1, server.countRequests("editMessageText"), "one edit in place: " + server.requests());
        assertEquals(0, server.countRequests("deleteMessage"), "nothing deleted: " + server.requests());
        assertEquals(0, server.countRequests("sendDocument"), "nothing uploaded: " + server.requests());
    }

    @Test
    void aShortStreamedReplyUploadsAFileLinkedWithoutAngleBrackets() {
        AgentService.writeWorkspaceFile(agent.name, "report-1809.csv", "a,b");

        sealStreamed("Here it is: [report-1809.csv](report-1809.csv)");

        assertUploadedOnce("report-1809.csv");
    }

    @Test
    void aShortStreamedReplyUploadsAFileLinkedByItsServeUrl() {
        AgentService.writeWorkspaceFile(agent.name, "report-1809.csv", "a,b");

        sealStreamed("Here it is: [the report](/api/agents/" + agent.id + "/files/report-1809.csv)");

        assertUploadedOnce("report-1809.csv");
    }

    @Test
    void aFileLinkedAfterAnOrdinaryLinkIsStillUploaded() {
        AgentService.writeWorkspaceFile(agent.name, "report-1809.csv", "a,b");

        sealStreamed("From [the site](https://example.com/a): [report-1809.csv](report-1809.csv)");

        assertUploadedOnce("report-1809.csv");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "See [the site](https://example.com/report.csv).",
            "Write to [them](mailto:someone@example.com).",
            "Jump to [the top](#top).",
            "It is in [the folder](.).",
            "Here it is: [gone-1809.csv](gone-1809.csv)",
            "Here it is: [outside](../../outside-1809.csv)"})
    void aShortStreamedReplyWhosePlainLinksNameNoFileIsEditedInPlaceAndLogsNothingAboutThem(String finalResponse) {
        var events = EventLogger.captureForTest(() -> sealStreamed(finalResponse));

        assertEditedInPlace();
        assertEquals(List.of("Streaming start (chat.type=private)"),
                events.stream().map(EventLogger.Captured::message).toList(), "the stream's own line alone");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Write it as `[report-1809.csv](report-1809.csv)`.",
            "Write it as:\n\n```\n[report-1809.csv](report-1809.csv)\n```"})
    void aPlainLinkShownAsCodeUploadsNothing(String finalResponse) {
        AgentService.writeWorkspaceFile(agent.name, "report-1809.csv", "a,b");

        sealStreamed(finalResponse);

        assertEditedInPlace();
    }

    @Test
    void aFileLinkedUnderALabelInCodeIsStillUploaded() {
        AgentService.writeWorkspaceFile(agent.name, "report-1809.csv", "a,b");

        sealStreamed("Run `make` first, then open [`report-1809.csv`](report-1809.csv)");

        assertEquals(1, server.countRequests("sendDocument"), "the file is uploaded: " + server.requests());
    }

    @Test
    void aPlainLinkToASkillsCredentialsUploadsNothing() throws Exception {
        var secret = AgentService.workspacePath(agent.name).resolve("skills/demo-1809/credentials/key.json");
        Files.createDirectories(secret.getParent());
        Files.writeString(secret, "{}");

        sealStreamed("Here it is: [key](skills/demo-1809/credentials/key.json)");

        assertEditedInPlace();
    }

    @Test
    void errorFallbackDeletesPlaceholderAndSendsErrorMessage() {
        // Drives errorFallback with a placeholder already
        // sent. Must delete and emit the fixed error string. Distinct from
        // seal's notifier path — error text differs.
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 9L, "private");
        pokePending(sink, "partial response");
        TelegramStreamingSinkTestHooks.flush(sink);
        assertNotNull(TelegramStreamingSinkTestHooks.messageId(sink));

        var beforeSends = (int) server.countRequests("sendMessage");

        // Classified, so a sink that sent the operator's remedy would name the provider below.
        var failure = new LlmErrorTemplates.Failure(
                LlmErrorTemplates.Remedy.INVALID_KEY, "openrouter", "gpt-4.1", null, null);
        sink.errorFallback(new LlmProvider.LlmException.ClientError("HTTP 401 from openrouter", failure));

        assertTrue(server.countRequests("deleteMessage") >= 1,
                "errorFallback must delete the placeholder");
        assertTrue(server.requests().stream()
                        .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                        .noneMatch(r -> r.body().contains("openrouter")),
                "a group guest must not learn which provider rejected which key");
        // JCLAW-1133: the notice is the 3-part template rather than the old fixed apology, and it
        // goes out plain — Telegram rejects stray markup, and an error that fails to send because
        // of its own formatting is the worst outcome on this path.
        boolean sawErrorBody = server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .anyMatch(r -> r.body().contains("What broke")
                        && r.body().contains("How to retry"));
        assertTrue(sawErrorBody,
                "errorFallback must emit a user-facing error sendMessage; bodies="
                        + server.requests().stream()
                                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                                .map(MockTelegramServer.RecordedRequest::body)
                                .toList());
        assertTrue(server.countRequests("sendMessage") > beforeSends,
                "errorFallback must dispatch at least one new sendMessage");
    }

    @Test
    void typingHeartbeatFiresImmediatelyWhenStarted() {
        // AC: typingHeartbeat lifecycle — start on first flush is not how
        // jclaw works (the heartbeat starts BEFORE the LLM call from
        // AgentRunner). Verify the heartbeat actually hits the wire when
        // started, then cancels on seal so no more pulses arrive.
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 10L, "private");
        sink.startTypingHeartbeat();
        assertTrue(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink));

        // initialDelay=0L: the first pulse is only a scheduler hop, a VT spawn and a loopback call away.
        AwaitFixture.await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> assertTrue(
                server.countRequests("sendChatAction") >= 1, "typing heartbeat must fire at least one sendChatAction"));

        sink.seal("");
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "seal must cancel the heartbeat");

        long countAtSeal = server.countRequests("sendChatAction");
        var window = Duration.ofMillis(150);
        AwaitFixture.await().during(window).atMost(window.plusSeconds(5))
                .failFast("a sendChatAction went out after seal",
                        () -> server.countRequests("sendChatAction") != countAtSeal)
                .untilAsserted(() -> assertEquals(countAtSeal, server.countRequests("sendChatAction"),
                        "no further sendChatAction after seal — heartbeat fully canceled"));
    }

    // ==================== JCLAW-369: reply target + topic-aware sink ====================

    @Test
    void placeholderSendCarriesReplyTargetAndTopicThread() {
        // The streaming placeholder is the turn's first message, so under the
        // default reply mode (first) it must carry reply_parameters for the
        // inbound message id, and message_thread_id for the (non-General) topic.
        ConfigService.delete("telegram.replyTo.mode"); // → default "first"
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 11L, "supergroup",
                4321, 88);
        pokePending(sink, "live preview tokens");
        TelegramStreamingSinkTestHooks.flush(sink);

        assertNotNull(TelegramStreamingSinkTestHooks.messageId(sink), "first flush must send a placeholder");
        String placeholderBody = server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(MockTelegramServer.RecordedRequest::body)
                .reduce("", (a, b) -> a + b);
        assertTrue(placeholderBody.contains("reply_parameters") && placeholderBody.contains("4321"),
                "placeholder must reply to the inbound message id; body=" + placeholderBody);
        assertTrue(placeholderBody.contains("allow_sending_without_reply"),
                "placeholder reply must set allow_sending_without_reply");
        assertTrue(placeholderBody.contains("message_thread_id") && placeholderBody.contains("88"),
                "placeholder must carry the non-General topic thread id");
    }

    @Test
    void placeholderSendOmitsReplyAndThreadForLegacySink() {
        // AC4 wire proof: a legacy sink (no reply target, no topic) sends a
        // plain placeholder with neither field — unchanged behavior.
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 12L, "private");
        pokePending(sink, "plain preview");
        TelegramStreamingSinkTestHooks.flush(sink);

        String body = server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(MockTelegramServer.RecordedRequest::body)
                .reduce("", (a, b) -> a + b);
        assertFalse(body.contains("reply_parameters"),
                "legacy sink placeholder must omit reply_parameters");
        assertFalse(body.contains("message_thread_id"),
                "legacy sink placeholder must omit message_thread_id");
    }

    // ==================== JF-197b: a stopped turn's notice ====================

    private static final String NOTICE = "This reply was stopped.";

    private List<JsonObject> sentMessages() {
        return server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject())
                .toList();
    }

    @Test
    void aStopLeavesThePartialAsItStoodAndRepliesWithTheNoticeOnceInTheSameChatAndTopic() {
        ConfigService.delete("telegram.replyTo.mode"); // → default "first"
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 14L, "supergroup", 4321, 88);
        pokePending(sink, "Half an answer");
        TelegramStreamingSinkTestHooks.flush(sink);
        assertNotNull(TelegramStreamingSinkTestHooks.messageId(sink), "test precondition: the partial is on screen");

        sink.stop(NOTICE);
        sink.stop(NOTICE);
        sink.update(" and more");
        sink.seal("Half an answer, and the rest.");

        var sent = sentMessages();
        assertEquals(2, sent.size(), "the placeholder, then the notice: " + server.requests());
        var notice = sent.get(1);
        assertEquals(NOTICE, notice.get("text").getAsString());
        assertEquals(CHAT_ID, notice.get("chat_id").getAsString());
        assertEquals(88, notice.get("message_thread_id").getAsInt());
        assertEquals(4321, notice.getAsJsonObject("reply_parameters").get("message_id").getAsInt());
        assertEquals(0, server.countRequests("editMessageText"), "no final edit follows the stop");
        assertEquals(0, server.countRequests("deleteMessage"), "the partial stays");
    }

    @Test
    void aStopTheTurnsOwnStopAnsweredSendsNothing() {
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 15L, "private", 4321, null);
        pokePending(sink, "Half an answer");
        TelegramStreamingSinkTestHooks.flush(sink);

        sink.stop(null);
        sink.seal("Half an answer, and the rest.");

        assertEquals(1, sentMessages().size(), "only the placeholder: " + server.requests());
        assertEquals(0, server.countRequests("editMessageText"));
        assertEquals(0, server.countRequests("deleteMessage"));
    }

    @Test
    void aStopAfterTheReplyWasDeliveredSendsNoNotice() {
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 16L, "private", 4321, null);

        sink.seal("The whole reply.");
        sink.stop(NOTICE);

        var sent = sentMessages();
        assertEquals(1, sent.size(), "only the reply: " + server.requests());
        assertEquals("The whole reply.", sent.getFirst().get("text").getAsString());
    }

    // ==================== JCLAW-375: ack-reaction lifecycle ====================

    @Test
    void ackReactionSetsWorkingOnStartAndSuccessOnSealWhenEnabled() {
        // AC2: ackReaction=on → 👀 on turn start (constructor), ✅ on seal.
        // The triggering message is the sink's replyToMessageId (= 4321 here).
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 20L, "private",
                    4321, null);
            // Constructor already placed the working reaction.
            assertEquals(1, server.countRequests("setMessageReaction"),
                    "turn-start must place the working reaction");
            assertReactionBody(server, "👀", 4321); // 👀

            sink.seal("All done.");
            assertEquals(2, server.countRequests("setMessageReaction"),
                    "seal must replace the working reaction with a success reaction");
            assertReactionBody(server, "✅", 4321); // ✅
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    @Test
    void ackReactionSetsErrorOnErrorFallbackWhenEnabled() {
        // AC2: ackReaction=on → ❌ on errorFallback.
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 21L, "private",
                    777, null);
            assertEquals(1, server.countRequests("setMessageReaction"),
                    "turn-start working reaction");
            sink.errorFallback(new RuntimeException("boom"));
            assertEquals(2, server.countRequests("setMessageReaction"),
                    "errorFallback must place the error reaction");
            assertReactionBody(server, "❌", 777); // ❌
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    @Test
    void ackReactionDisabledByDefaultSendsNoReaction() {
        // AC2: default off — no setMessageReaction at any point in the lifecycle.
        ConfigService.delete("telegram.ackReaction"); // → default off
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 22L, "private",
                999, null);
        sink.seal("done");
        assertEquals(0, server.countRequests("setMessageReaction"),
                "ack lifecycle off by default — no reaction calls; requests=" + server.requests());
    }

    @Test
    void ackReactionNoOpWhenReplyTargetIsNull() {
        // AC2: no-op when replyToMessageId is null even if the feature is on —
        // there is no message to react to.
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 23L, "private");
            sink.seal("done");
            assertEquals(0, server.countRequests("setMessageReaction"),
                    "null reply target must suppress the ack lifecycle; requests=" + server.requests());
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    // ==================== JF-223: a stopped turn's ack reaction ====================

    private static final String CLEARED = "(cleared)";

    private static String reaction(int messageId, String emoji) {
        return CHAT_ID + "/" + messageId + " " + emoji;
    }

    /** Each setMessageReaction the bot sent, in order, as {@link #reaction}: its emoji, or {@link #CLEARED}. */
    private List<String> reactionsSent() {
        return server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("setMessageReaction"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject())
                .map(b -> {
                    var emojis = b.getAsJsonArray("reaction").asList().stream()
                            .map(e -> e.getAsJsonObject().get("emoji").getAsString())
                            .toList();
                    return CHAT_ID.equals(b.get("chat_id").getAsString())
                            ? reaction(b.get("message_id").getAsInt(), emojis.isEmpty() ? CLEARED : String.join(",", emojis))
                            : "wrong chat " + b;
                })
                .toList();
    }

    private List<String> sentTexts() {
        return sentMessages().stream().map(m -> m.get("text").getAsString()).toList();
    }

    @Test
    void aStopClearsTheWorkingReactionAndNothingAfterItSetsAnother() {
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 24L, "private", 4321, null);
            pokePending(sink, "Half an answer");
            TelegramStreamingSinkTestHooks.flush(sink);

            sink.stop(NOTICE);
            sink.stop(NOTICE);
            sink.seal("Half an answer, and the rest.");
            sink.errorFallback(new RuntimeException("late"));

            assertEquals(List.of(reaction(4321, "👀"), reaction(4321, CLEARED)), reactionsSent());
            assertEquals(List.of("Half an answer", NOTICE), sentTexts());
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    @Test
    void aStopTheTurnsOwnStopAnsweredStillClearsTheWorkingReaction() {
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 25L, "private", 4321, null);

            sink.stop(null);

            assertEquals(List.of(reaction(4321, "👀"), reaction(4321, CLEARED)), reactionsSent());
            assertEquals(List.of(), sentTexts());
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    @Test
    void aCancelClearsTheWorkingReactionAndNothingAfterItSetsAnother() {
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 26L, "private", 555, null);
            pokePending(sink, "Half an answer");
            TelegramStreamingSinkTestHooks.flush(sink);

            sink.cancel();
            sink.cancel();
            sink.seal("Half an answer, and the rest.");
            sink.stop(NOTICE);

            assertEquals(List.of(reaction(555, "👀"), reaction(555, CLEARED)), reactionsSent());
            assertEquals(List.of("Half an answer"), sentTexts());
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    @Test
    void aStopOrCancelAfterTheReplyWasDeliveredLeavesTheSuccessReaction() {
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 27L, "private", 4321, null);

            sink.seal("The whole reply.");
            sink.stop(NOTICE);
            sink.cancel();

            assertEquals(List.of(reaction(4321, "👀"), reaction(4321, "✅")), reactionsSent());
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    @Test
    void aStopOrCancelAfterAnErrorLeavesTheErrorReaction() {
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 28L, "private", 777, null);

            sink.errorFallback(new RuntimeException("boom"));
            sink.cancel();
            sink.stop(NOTICE);

            assertEquals(List.of(reaction(777, "👀"), reaction(777, "❌")), reactionsSent());
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    @Test
    void withTheAckReactionOffAStopAndACancelSetNoReaction() {
        ConfigService.delete("telegram.ackReaction"); // → default off
        var stopped = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 29L, "private", 4321, null);
        var canceled = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 31L, "private", 4322, null);

        stopped.stop(NOTICE);
        canceled.cancel();

        assertEquals(List.of(), reactionsSent());
        assertEquals(List.of(NOTICE), sentTexts());
    }

    @Test
    void withNoMessageToReactToAStopAndACancelSetNoReaction() {
        ConfigService.set("telegram.ackReaction", "on");
        try {
            var stopped = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 32L, "private");
            var canceled = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 33L, "private");

            stopped.stop(NOTICE);
            canceled.cancel();

            assertEquals(List.of(), reactionsSent());
            assertEquals(List.of(NOTICE), sentTexts());
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    @Test
    void aStopWhoseReactionTelegramRefusesStillSendsTheNotice() {
        ConfigService.set("telegram.ackReaction", "on");
        server.respondWith("setMessageReaction", 400,
                "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: REACTION_INVALID\"}");
        try {
            var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 34L, "private", 4321, null);

            sink.stop(NOTICE);

            assertEquals(List.of(reaction(4321, "👀"), reaction(4321, CLEARED)), reactionsSent());
            assertEquals(List.of(NOTICE), sentTexts());
        } finally {
            ConfigService.delete("telegram.ackReaction");
        }
    }

    private static void assertReactionBody(MockTelegramServer server, String emojiEscape, int messageId) {
        boolean found = server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("setMessageReaction"))
                .anyMatch(r -> r.body().contains(emojiEscape)
                        && r.body().contains("\"message_id\":" + messageId));
        assertTrue(found, "expected a setMessageReaction carrying " + emojiEscape
                + " for message " + messageId + "; bodies=" + server.requests().stream()
                        .filter(r -> r.method().equalsIgnoreCase("setMessageReaction"))
                        .map(MockTelegramServer.RecordedRequest::body).toList());
    }

    @Test
    void typingHeartbeatCarriesTopicThreadIncludingGeneral() {
        // AC3: the typing heartbeat scopes the indicator to the topic, with
        // General (thread id 1) INCLUDED — unlike sends.
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 13L, "supergroup",
                null, 1);
        sink.startTypingHeartbeat();
        AwaitFixture.await().untilAsserted(() -> assertTrue(server.countRequests("sendChatAction") >= 1,
                "typing heartbeat must fire at least once"));
        String body = server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendChatAction"))
                .map(MockTelegramServer.RecordedRequest::body)
                .reduce("", (a, b) -> a + b);
        assertTrue(body.contains("message_thread_id"),
                "typing action must carry the topic thread id (General included)");
        sink.seal("");
    }

    // ==================== JF-1398: tool progress in the placeholder ====================

    private List<String> texts(String method) {
        return server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase(method))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                .toList();
    }

    private TelegramStreamingSink sinkShowingWebSearch(long conversationId) {
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, conversationId, "private", 4321, null);
        sink.toolProgress("web_search");
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("Working…\n• web_search"), texts("sendMessage")));
        return sink;
    }

    @Test
    void theToolsShowInThePlaceholderUntilTheReplyReplacesIt() {
        var sink = sinkShowingWebSearch(40L);
        sink.toolProgress("web_fetch");
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("Working…\n• web_search\n• web_fetch"),
                texts("editMessageText")));

        sink.seal("The answer.");

        assertEquals(1, server.countRequests("sendMessage"), "the placeholder is the reply: " + server.requests());
        assertEquals(List.of("Working…\n• web_search\n• web_fetch", "The answer."), texts("editMessageText"));
        assertEquals(0, server.countRequests("deleteMessage"));
    }

    @Test
    void theReplysFirstWordsReplaceTheToolsAndLaterToolsStayOut() {
        var sink = sinkShowingWebSearch(41L);
        sink.update("Here is");
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("Here is"), texts("editMessageText")));

        sink.toolProgress("read_file");
        sink.seal("Here is the answer.");

        assertEquals(List.of("Here is", "Here is the answer."), texts("editMessageText"));
        assertEquals(1, server.countRequests("sendMessage"));
    }

    @Test
    void aTurnThatRanToolsAndWroteNothingDeletesTheWorkingMessage() {
        var sink = sinkShowingWebSearch(42L);

        sink.seal("");

        assertEquals(1, server.countRequests("deleteMessage"), "requests=" + server.requests());
        assertEquals(0, server.countRequests("editMessageText"), "no edit to an empty text");
        assertEquals(1, server.countRequests("sendMessage"), "nothing sent in its place");
    }

    @Test
    void aStopAfterOnlyToolsDeletesTheWorkingMessageAndSendsTheNotice() {
        var sink = sinkShowingWebSearch(43L);

        sink.stop(NOTICE);

        assertEquals(1, server.countRequests("deleteMessage"), "requests=" + server.requests());
        assertEquals(List.of("Working…\n• web_search", NOTICE), texts("sendMessage"));
    }

    @Test
    void aCancelAfterOnlyToolsDeletesTheWorkingMessage() {
        var sink = sinkShowingWebSearch(44L);

        sink.cancel();

        assertEquals(1, server.countRequests("deleteMessage"), "requests=" + server.requests());
        assertEquals(1, server.countRequests("sendMessage"));
    }

    @Test
    void aFailedTurnAfterOnlyToolsLeavesNoWorkingMessage() {
        var sink = sinkShowingWebSearch(45L);

        sink.errorFallback(new IllegalStateException("upstream down"));

        assertEquals(1, server.countRequests("deleteMessage"), "requests=" + server.requests());
        var sent = texts("sendMessage");
        assertEquals(2, sent.size(), "the placeholder, then the error notice: " + sent);
        assertTrue(sent.get(1).contains("What broke"), sent.get(1));
    }

    @Test
    void aCancelAfterOnlyTheCompactionNoticeDeletesIt() {
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 46L, "private");
        sink.compacting("Compacting this conversation (~182k tokens)…");
        assertEquals(1, server.countRequests("sendMessage"), "test precondition: the notice is on screen");

        sink.cancel();

        assertEquals(1, server.countRequests("deleteMessage"), "requests=" + server.requests());
    }

    @Test
    void aWorkingMessageThatLandsAfterTheTurnEndedIsDeleted() {
        var release = new CountDownLatch(1);
        server.holdNext("sendMessage", release);
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 47L, "private");
        sink.toolProgress("web_search");
        AwaitFixture.await().untilAsserted(() -> assertEquals(1, server.countRequests("sendMessage")));
        try {
            // The send is held past the 2 s a cancel waits for it, so the cancel finds no message to delete.
            sink.cancel();
            assertEquals(0, server.countRequests("deleteMessage"), "test precondition: the send was still held");
        } finally {
            release.countDown();
        }

        AwaitFixture.await().untilAsserted(() -> assertEquals(1, server.countRequests("deleteMessage")));
    }

    // ==================== JF-1399: a newer message takes the reply back ====================

    @Test
    void aRetractDeletesThePartialReplyAndSendsNothing() {
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 48L, "private", 4321, null);
        pokePending(sink, "Half an answer");
        TelegramStreamingSinkTestHooks.flush(sink);
        assertNotNull(TelegramStreamingSinkTestHooks.messageId(sink), "test precondition: the partial is on screen");

        sink.retract();
        sink.retract();
        sink.seal("Half an answer, and the rest.");

        assertEquals(1, server.countRequests("deleteMessage"), "requests=" + server.requests());
        assertEquals(List.of("Half an answer"), texts("sendMessage"), "no notice, and nothing after it");
        assertEquals(0, server.countRequests("editMessageText"));
    }

    @Test
    void aRetractOfAReplyAlreadyDeliveredTakesNothingBack() {
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 49L, "private");
        pokePending(sink, "The whole reply.");
        TelegramStreamingSinkTestHooks.flush(sink);
        sink.seal("The whole reply.");

        sink.retract();

        assertEquals(0, server.countRequests("deleteMessage"), "requests=" + server.requests());
    }

    // ==================== JCLAW-384: streamed reply lands in the bot-sent-id cache ====================

    @Test
    void streamedReplyIsRecordedInBotSentIdCache() {
        // The streamed reply bubble is sent by the sink's placeholder path, not
        // TelegramChannel's direct send methods, so before JCLAW-384 it never
        // reached the bot-sent-id cache and notify=own under-notified on it.
        // After a placeholder send, wasSentByBot(token, chat, thatId) must be true.
        var sink = new TelegramStreamingSink(BOT_TOKEN, CHAT_ID, agent, 30L, "private");

        // Cold cache: the reply id is unknown before any send.
        assertFalse(TelegramChannel.wasSentByBot(BOT_TOKEN, CHAT_ID, 1),
                "cache must be cold before the placeholder send");

        // Force the placeholder send (sets messageId from the mock response).
        pokePending(sink, "live preview tokens");
        TelegramStreamingSinkTestHooks.flush(sink);

        Integer replyId = TelegramStreamingSinkTestHooks.messageId(sink);
        assertNotNull(replyId, "placeholder send must set the reply message id");
        assertTrue(TelegramChannel.wasSentByBot(BOT_TOKEN, CHAT_ID, replyId),
                "the streamed reply message id must be recorded in the bot-sent-id cache");

        // Sealing to the happy-path edit keeps the same id recorded.
        sink.seal("This is the **final** response.");
        assertTrue(TelegramChannel.wasSentByBot(BOT_TOKEN, CHAT_ID, replyId),
                "the recorded reply id must survive seal's in-place HTML edit");
    }
}
