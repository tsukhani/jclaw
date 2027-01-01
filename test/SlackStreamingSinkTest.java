import channels.SlackMarkdownFormatter;
import channels.SlackStreamingSink;
import channels.SlackStreamingSink.Slacker;
import llm.LlmProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import services.AgentService;
import services.AttachmentService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.AppClock;
import utils.LlmErrorTemplates;

import java.io.File;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * JCLAW-341/346: the sink's two live-reply modes, exercised with an injected
 * {@link Slacker} (no Slack API) and throttle 0 so every update flushes
 * deterministically. Native (assistant thread + recipient) does
 * start → append → stop; off-thread does the chat.update draft preview
 * (post → edit → final formatted edit), with a single-post fallback when no
 * token ever arrives.
 */
class SlackStreamingSinkTest extends TransactionalUnitTest {

    static final class FakeSlacker implements Slacker {
        final List<String> appended = new ArrayList<>();
        final List<String> fallbackPosts = new ArrayList<>();
        final List<String> fallbackThreads = new ArrayList<>();
        int stopStreams = 0;
        /** Every stream, post and edit call, in order; written from the reader and the turn thread alike. */
        final List<String> calls = new CopyOnWriteArrayList<>();
        /** When set, startStream opens {@code startEntered} and returns once {@code startRelease} opens. */
        volatile CountDownLatch startEntered;
        volatile CountDownLatch startRelease;
        final List<String> statuses = new ArrayList<>();
        final List<String> posted = new ArrayList<>();   // JCLAW-346 draft placeholder posts
        final List<String> edited = new ArrayList<>();    // JCLAW-346 draft edits
        final List<String> uploaded = new ArrayList<>();  // generated-media uploads (display names)
        boolean stopped = false;
        String startResult = "1700000000.0001";
        String postResult = "1700000099.0001";
        boolean editResult = true;
        String startedThread;
        String startedUser;
        String startedInitial;
        /** While one is set, its call records itself and then throws it, as an SDK error the live client does not catch. */
        volatile RuntimeException startFailure;
        volatile RuntimeException appendFailure;
        volatile RuntimeException postFailure;
        volatile RuntimeException editFailure;
        volatile RuntimeException statusFailure;
        /** What appendStream answers: null for a success, else Slack's error code. */
        String appendRefusal;
        /** Runs inside appendStream before it returns or throws, as the time a slow call takes. */
        volatile Runnable whileAppending;

        @Override public String startStream(String channelId, String threadTs, String recipientUserId, String initialMarkdown) {
            startedThread = threadTs;
            startedUser = recipientUserId;
            startedInitial = initialMarkdown;
            calls.add("startStream " + initialMarkdown);
            if (startFailure != null) throw startFailure;
            var release = startRelease;
            if (release != null) {
                startEntered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            return startResult;
        }

        @Override public String appendStream(String channelId, String ts, String markdownDelta) {
            appended.add(markdownDelta);
            calls.add("appendStream " + markdownDelta);
            var slow = whileAppending;
            if (slow != null) slow.run();
            if (appendFailure != null) throw appendFailure;
            return appendRefusal;
        }

        @Override public boolean stopStream(String channelId, String ts) {
            stopped = true;
            stopStreams++;
            calls.add("stopStream " + ts);
            return true;
        }

        @Override public void setStatus(String channelId, String threadTs, String status) {
            statuses.add(status);
            if (statusFailure != null) throw statusFailure;
        }

        @Override public boolean postFallback(String channelId, String text, String threadTs) {
            fallbackPosts.add(text);
            fallbackThreads.add(threadTs);
            calls.add("postFallback " + text + " in " + threadTs);
            return true;
        }

        @Override public String postMessage(String channelId, String text, String threadTs) {
            posted.add(text);
            calls.add("postMessage " + text);
            if (postFailure != null) throw postFailure;
            return postResult;
        }

        @Override public boolean editMessage(String channelId, String ts, String text) {
            edited.add(text);
            calls.add("editMessage " + text);
            if (editFailure != null) throw editFailure;
            return editResult;
        }

        boolean deleteResult = true;

        @Override public boolean deleteMessage(String channelId, String ts) {
            calls.add("deleteMessage " + ts);
            return deleteResult;
        }

        /** An upload of the file so named throws, as a network failure inside the uploader would. */
        String failUploadOf;

        @Override public boolean uploadFile(String peerId, String threadTs, File file, String displayName, String caption) {
            uploaded.add(displayName);
            if (displayName.equals(failUploadOf)) throw new IllegalStateException("upload refused");
            return true;
        }
    }

    @Test
    void nativeStreamsWhenThreadAndUserPresent() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        sink.update("Hel");
        sink.update("lo");
        sink.seal("Hello");
        assertEquals("U1", f.startedUser);
        assertEquals("1700.0", f.startedThread);
        // Lazy start: the first token seeds the stream (never an empty message);
        // subsequent deltas append (throttle 0 → each flushes).
        assertEquals("Hel", f.startedInitial);
        assertEquals(List.of("lo"), f.appended);
        assertTrue(f.stopped, "stream must be finalized");
        assertTrue(f.fallbackPosts.isEmpty(), "native path must not post a fallback");
        assertTrue(f.posted.isEmpty(), "native path must not use the draft preview");
        // "is typing…" set at begin, cleared at seal.
        assertEquals(List.of("is typing...", ""), f.statuses);
    }

    @Test
    void noStatusWhenOffThread() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        sink.seal("hi");
        assertTrue(f.statuses.isEmpty(), "no thread → no assistant status");
    }

    @Test
    void fallbackWhenStartStreamFails() {
        var f = new FakeSlacker();
        f.startResult = null; // startStream failed (e.g. app not an AI Assistant)
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        sink.update("x");
        sink.seal("done");
        assertTrue(f.appended.isEmpty());
        // canStream was true, so the draft preview never engaged; seal posts once.
        assertEquals(List.of("done"), f.fallbackPosts);
        assertTrue(f.posted.isEmpty());
    }

    @Test
    void errorPostsNoticeWhenNotStreaming() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        sink.errorFallback(new RuntimeException("boom"));
        assertEquals(1, f.fallbackPosts.size());
        // JCLAW-1133: the notice is the 3-part template, converted to Slack mrkdwn — CommonMark
        // ** would arrive as literal asterisks, which is what SlackMarkdownFormatter prevents.
        var posted = f.fallbackPosts.getFirst();
        assertTrue(posted.contains("What broke"), posted);
        assertTrue(posted.contains("How to retry"), posted);
        assertFalse(posted.contains("**"), "mrkdwn, not raw CommonMark: " + posted);
    }

    /** Everyone in the channel reads the notice, so the classified remedy stays in the log. */
    @Test
    void errorNoticeNeverShowsTheChannelTheProviderOrItsKey() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        var failure = new LlmErrorTemplates.Failure(
                LlmErrorTemplates.Remedy.INVALID_KEY, "openrouter", "gpt-4.1", null, null);
        sink.errorFallback(new LlmProvider.LlmException.ClientError("HTTP 401 from openrouter", failure));
        var posted = f.fallbackPosts.getFirst();
        assertFalse(posted.contains("openrouter"), posted);
        assertFalse(posted.contains("gpt-4.1"), posted);
        assertFalse(posted.contains("API key"), posted);
    }

    // ── JCLAW-346: off-thread chat.update draft preview ──

    @Test
    void draftPreviewPostsThenFinalEditsOffThread() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L); // off-thread → draft preview
        sink.begin();
        sink.update("Hi");          // first token posts the placeholder
        sink.update(" there");      // throttle 0 → edit with the accumulated raw text
        sink.seal("**Hi there**");  // final edit → mrkdwn-formatted
        assertEquals(List.of("Hi"), f.posted, "first token posts the draft placeholder");
        assertEquals(2, f.edited.size(), "a live edit + the final formatted edit");
        assertEquals("Hi there", f.edited.getFirst(), "live edit shows the raw accumulated text");
        assertFalse(f.edited.get(1).contains("**"), "final edit is mrkdwn-formatted, not raw CommonMark");
        assertTrue(f.edited.get(1).contains("Hi there"));
        assertTrue(f.fallbackPosts.isEmpty(), "draft path must not post a fallback");
        assertTrue(f.appended.isEmpty(), "draft path must not use the native append");
    }

    @Test
    void draftFallsBackToSinglePostWhenNoTokens() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        sink.seal("only at the end"); // no tokens → no draft posted → single fallback post
        assertTrue(f.posted.isEmpty());
        assertTrue(f.edited.isEmpty());
        assertEquals(List.of("only at the end"), f.fallbackPosts);
    }

    @Test
    void draftToolProgressShownThenReplacedByReply() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        sink.toolProgress("search_web"); // posts the "Working…" placeholder
        sink.toolProgress("read_file");  // edits to add the second line
        sink.update("the answer");       // real token → edits to the reply, replacing progress
        assertEquals(List.of("Working…\n• search_web"), f.posted);
        assertEquals(List.of("Working…\n• search_web\n• read_file", "the answer"), f.edited);
    }

    @Test
    void theDraftListsTheLastEightToolsAndDropsTheOldest() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        IntStream.rangeClosed(1, 9).forEach(i -> sink.toolProgress("tool_" + i));
        assertEquals("Working…\n• tool_1\n• tool_2\n• tool_3\n• tool_4\n• tool_5\n• tool_6\n• tool_7\n• tool_8",
                f.edited.get(6), "eight tools: all eight listed");
        assertEquals("Working…\n• tool_2\n• tool_3\n• tool_4\n• tool_5\n• tool_6\n• tool_7\n• tool_8\n• tool_9",
                f.edited.getLast(), "the ninth drops the first");
    }

    @Test
    void theCompactionNoticeShowsInTheDraftUntilTheReplyReplacesIt() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        sink.compacting("Compacting this conversation (~182k tokens)…");
        sink.update("the answer");
        assertEquals(List.of("Working…\n• Compacting this conversation (~182k tokens)…"), f.posted);
        assertEquals(List.of("the answer"), f.edited);
    }

    @Test
    void inAnAssistantThreadTheCompactionNoticeReplacesTheTypingStatus() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        sink.compacting("Compacting this conversation (~182k tokens)…");
        assertEquals(List.of("is typing...", "is compacting this conversation (~182k tokens)..."), f.statuses);
        assertTrue(f.posted.isEmpty(), "the status line carries it, not a draft");
    }

    // ── Files: the ones the reply links, and out-of-band generated media (generate_image et al.) ──
    //
    // A tool-generated attachment is persisted out-of-band and the generating tool
    // tells the model NOT to link it in prose, so the linked-file upload never sends
    // it — the image was silently dropped on Slack while the web UI rendered it from
    // the DB/SSE. The runner now feeds the sink the uuids; seal must resolve each
    // persisted file and upload it via the Slacker seam. Every upload is done by the
    // time seal returns (JF-263): a channel turn frees its conversation then.

    @Test
    void aFileTheReplyLinksIsUploadedOnceBeforeSealReturns() {
        var agent = AgentService.create("slack-linked-file-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "annealing.md", "# Annealing");
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C-linked", null, "U1", f, 0L, agent.name);

        sink.seal("The story is saved as [the story](annealing.md), and again [here](annealing.md).");

        assertEquals(List.of("annealing.md"), f.uploaded);
    }

    @Test
    void aReplyLinkingNoWorkspaceFileUploadsNothing() {
        var agent = AgentService.create("slack-no-file-agent", "openrouter", "gpt-4.1");
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C-linked", null, "U1", f, 0L, agent.name);

        sink.seal("See [the docs](https://example.com/annealing.md) and [a missing file](missing.md).");

        assertEquals(List.of(), f.uploaded);
    }

    @Test
    void aFailedUploadNeitherSkipsTheNextFileNorEscapesTheSeal() {
        var agent = AgentService.create("slack-failed-upload-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "first.md", "# First");
        AgentService.writeWorkspaceFile(agent.name, "second.md", "# Second");
        var f = new FakeSlacker();
        f.failUploadOf = "first.md";
        var sink = new SlackStreamingSink("C-linked", null, "U1", f, 0L, agent.name);

        sink.seal("Saved [first.md](first.md) and [second.md](second.md).");

        assertEquals(List.of("first.md", "second.md"), f.uploaded);
    }

    @Test
    void generatedAttachmentUploadedToSlackAtSeal() {
        var agent = AgentService.create("slack-genmedia-agent", "openrouter", "gpt-4.1");
        var uuid = Tx.run(() -> {
            var conv = ConversationService.findOrCreate(agent, "slack", "C-genmedia");
            var msg = ConversationService.appendAssistantMessage(conv, null, "[]");
            return AttachmentService.persistGeneratedAttachment(
                    agent, msg, new byte[]{(byte) 0x89, 'P', 'N', 'G'}, "image/png", "{}", "chart.png").uuid;
        });

        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C-genmedia", null, "U1", f, 0L);
        sink.collectGeneratedAttachments(List.of(uuid));
        sink.seal("Here's the chart.");

        assertEquals(List.of("chart.png"), f.uploaded,
                "the out-of-band generated image must be uploaded to Slack at seal");
    }

    @Test
    void noUploadWhenNoGeneratedMediaCollected() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.seal("just text");
        assertTrue(f.uploaded.isEmpty(), "a turn with no generated attachment must upload nothing");
    }

    @Test
    void nativeIgnoresToolProgress() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L); // thread+user → native
        sink.begin();
        sink.toolProgress("search_web");
        assertTrue(f.posted.isEmpty(), "native mode shows no draft tool progress");
        assertTrue(f.edited.isEmpty());
    }

    @Test
    void draftStopsLiveEditsPastLengthCap() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        sink.update("x".repeat(4000)); // > DRAFT_PREVIEW_MAX → no live post, draft stopped
        sink.seal("x".repeat(4000));
        assertTrue(f.posted.isEmpty(), "oversize live preview must not post");
        assertTrue(f.edited.isEmpty());
        assertEquals(1, f.fallbackPosts.size(), "seal posts the full reply once");
    }

    @Test
    void draftErrorEditsInPlaceAfterDraftPosted() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();
        sink.update("partial");      // posts the draft placeholder
        sink.errorFallback(new RuntimeException("boom"));
        assertEquals(List.of("partial"), f.posted);
        assertEquals(1, f.edited.size(), "error edits the draft in place");
        var edited = f.edited.getFirst();
        assertTrue(edited.contains("What broke"), edited);
        assertTrue(edited.contains("How to retry"), edited);
        assertFalse(edited.contains("**"), "mrkdwn, not raw CommonMark: " + edited);
        assertTrue(f.fallbackPosts.isEmpty());
    }

    // --- JF-197b: a stopped turn ---

    private static final String NOTICE = "This reply was stopped.";

    @Test
    void aStopClosesTheStreamWithWhatItStreamedAndPostsTheNoticeInTheThreadOnce() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        sink.update("Hel");
        sink.update("lo");

        sink.stop(NOTICE);
        sink.stop(NOTICE);
        sink.update(" world");
        sink.seal("Hello world");
        sink.errorFallback(new RuntimeException("late"));

        assertEquals("Hel", f.startedInitial);
        assertEquals(List.of("lo"), f.appended, "nothing is appended after the stop");
        assertEquals(1, f.stopStreams, "the stream is closed once, by the stop");
        assertEquals(List.of(NOTICE), f.fallbackPosts);
        assertEquals(List.of("1700.0"), f.fallbackThreads, "the notice goes in the reply's thread");
        assertEquals(List.of("is typing...", ""), f.statuses);
        assertEquals(List.of(), f.edited);
    }

    @Test
    void aStopOffThreadLeavesTheDraftAsItStoodAndPostsTheNotice() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.update("Hel");
        sink.update("lo");

        sink.stop(NOTICE);
        sink.seal("Hello");

        assertEquals(List.of("Hel"), f.posted);
        assertEquals(List.of("Hello"), f.edited, "the draft keeps its last live edit, with no final one");
        assertEquals(List.of(NOTICE), f.fallbackPosts);
        assertEquals(0, f.stopStreams);
    }

    @Test
    void aStopTheTurnsOwnStopAnsweredClosesTheStreamAndPostsNothing() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        sink.update("Hel");

        sink.stop(null);
        assertEquals(1, f.stopStreams, "the stop closed the stream");
        sink.seal("Hello");

        assertEquals(1, f.stopStreams);
        assertEquals(List.of(), f.fallbackPosts);
        assertEquals(List.of(), f.appended);
    }

    @Test
    void aStopAfterTheReplyWasSealedPostsNothing() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        sink.update("Hello");
        sink.seal("Hello");

        sink.stop(NOTICE);

        assertEquals(1, f.stopStreams, "the seal closed the stream");
        assertEquals(List.of(), f.fallbackPosts);
    }

    @Test
    void aStopThatArrivesWhileTheStreamIsStartingClosesThatStreamAndNothingIsAppendedAfter() throws Exception {
        var f = new FakeSlacker();
        f.startEntered = new CountDownLatch(1);
        f.startRelease = new CountDownLatch(1);
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        // The first token batch starts the stream on the model stream's reader thread.
        var reader = Thread.ofPlatform().start(() -> sink.update("Hel"));
        assertTrue(f.startEntered.await(10, TimeUnit.SECONDS), "test precondition: the stream is starting");
        var stopper = Thread.ofPlatform().start(() -> sink.stop(NOTICE));
        AwaitFixture.await().pollInterval(Duration.ofMillis(5))
                .failFast("test precondition: the stop returned while the stream was starting", () -> !stopper.isAlive())
                .untilAsserted(() -> assertEquals(Thread.State.WAITING, stopper.getState(),
                        "test precondition: the stop waits on the stream that is starting"));
        f.startRelease.countDown();
        reader.join(10_000);
        stopper.join(10_000);

        sink.update("lo");
        sink.seal("Hello");

        assertEquals(List.of("startStream Hel", "stopStream 1700000000.0001",
                "postFallback " + NOTICE + " in 1700.0"), f.calls);
    }

    // JF-1403: a newer message of the same person's takes the reply back, with no notice.

    @Test
    void aRetractOfADraftReplyDeletesItAndSendsNothingMore() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.update("Hel");

        sink.retract();
        sink.retract();
        sink.update("lo");
        sink.seal("Hello");

        assertEquals(List.of("postMessage Hel", "deleteMessage " + f.postResult), f.calls);
    }

    @Test
    void aRetractOfANativeStreamClosesItDeletesItAndClearsTheStatus() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        sink.update("Hel");

        sink.retract();

        assertEquals(List.of("startStream Hel", "stopStream " + f.startResult, "deleteMessage " + f.startResult),
                f.calls);
        assertEquals("", f.statuses.getLast(), "the typing status is cleared");
    }

    @Test
    void aRetractWhoseDeleteFailsLeavesTheReplyAsItStood() {
        var f = new FakeSlacker();
        f.deleteResult = false;
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.update("Hel");

        sink.retract();

        assertEquals(List.of("postMessage Hel", "deleteMessage " + f.postResult), f.calls);
    }

    @Test
    void aRetractBeforeAnythingWasPostedSendsNothingAndClearsTheStatus() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();

        sink.retract();

        assertEquals(List.of(), f.calls);
        assertEquals(List.of("is typing...", ""), f.statuses);
    }

    @Test
    void aRetractAfterTheReplyWasDeliveredTakesNothingBack() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.update("Hel");
        sink.seal("Hello");

        sink.retract();

        assertEquals(List.of("postMessage Hel", "editMessage Hello"), f.calls);
    }

    // JF-1454: Slack keeps one status line per thread, and the sinks of a reply taken back, of the message that took
    // it back, and of the turn answering that message all write it at once.

    @Test
    void anOlderSinksEndLeavesTheStatusLineANewerSinkInTheThreadShows() {
        var f = new FakeSlacker();
        var older = new SlackStreamingSink("C-owner", "1700.1", "U1", f, 0L);
        var newer = new SlackStreamingSink("C-owner", "1700.1", "U1", f, 0L);
        older.begin();
        older.update("Hel");
        newer.begin();

        older.retract();
        assertEquals(List.of("is typing...", "is typing..."), f.statuses, "the newer sink's status still shows");
        assertEquals(List.of("startStream Hel", "stopStream " + f.startResult, "deleteMessage " + f.startResult),
                f.calls, "the older reply is still taken back");

        newer.seal("Hello");
        assertEquals(List.of("is typing...", "is typing...", ""), f.statuses, "the newer sink's own end clears it");
    }

    @Test
    void anOlderSinksCompactionNoticeLeavesTheStatusLineANewerSinkInTheThreadShows() {
        var f = new FakeSlacker();
        var older = new SlackStreamingSink("C-owner-compact", "1700.1", "U1", f, 0L);
        var newer = new SlackStreamingSink("C-owner-compact", "1700.1", "U1", f, 0L);
        older.begin();
        newer.begin();

        older.compacting("Compacting this conversation (~182k tokens)…");

        assertEquals(List.of("is typing...", "is typing..."), f.statuses);
        assertTrue(f.posted.isEmpty(), "nor does it post the notice as a draft");
    }

    @Test
    void aSinkThatEndsBeforeTheNextInTheThreadBeginsClearsTheStatusAndTheNextShowsItAgain() {
        var f = new FakeSlacker();
        var first = new SlackStreamingSink("C-owner-turns", "1700.1", "U1", f, 0L);
        var second = new SlackStreamingSink("C-owner-turns", "1700.1", "U1", f, 0L);
        first.begin();
        first.seal("Hello");
        second.begin();
        second.seal("Again");

        assertEquals(List.of("is typing...", "", "is typing...", ""), f.statuses);
    }

    @Test
    void aSinkInAnotherThreadOfTheChannelClearsOnlyItsOwnThreadsStatus() {
        var here = new FakeSlacker();
        var there = new FakeSlacker();
        var sinkHere = new SlackStreamingSink("C-owner-threads", "1700.1", "U1", here, 0L);
        var sinkThere = new SlackStreamingSink("C-owner-threads", "1700.2", "U1", there, 0L);
        sinkHere.begin();
        sinkThere.begin();

        sinkHere.seal("Hello");

        assertEquals(List.of("is typing...", ""), here.statuses);
        assertEquals(List.of("is typing..."), there.statuses, "the other thread's status line is its own");
    }

    @Test
    void aBlankSealWithNothingPostedPostsNothing() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();

        sink.seal("");

        assertEquals(List.of(), f.calls, "a message that interrupted runs next, so it has no reply of its own here");
    }

    // JF-1401: a draft that shows only tool progress never outlives a turn that ends with no reply.

    @Test
    void aCancelOfATurnShowingOnlyToolProgressDeletesThatDraft() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.toolProgress("web_search");

        sink.cancel();

        assertEquals(List.of("postMessage Working…\n• web_search", "deleteMessage " + f.postResult), f.calls);
    }

    @Test
    void aCancelWhoseDeleteFailsEditsTheToolProgressDraftToStopped() {
        var f = new FakeSlacker();
        f.deleteResult = false;
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.toolProgress("web_search");

        sink.cancel();

        assertEquals(List.of("postMessage Working…\n• web_search", "deleteMessage " + f.postResult,
                "editMessage Stopped."), f.calls);
    }

    @Test
    void aCancelOfTheCompactionNoticesDraftDeletesIt() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.compacting("Compacting this conversation (~182k tokens)…");

        sink.cancel();

        assertEquals(List.of("postMessage Working…\n• Compacting this conversation (~182k tokens)…",
                "deleteMessage " + f.postResult), f.calls);
    }

    @Test
    void aCancelOfADraftShowingReplyTextLeavesItAsItStood() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.toolProgress("web_search");
        sink.update("Hel");

        sink.cancel();

        assertEquals(List.of("postMessage Working…\n• web_search", "editMessage Hel"), f.calls);
    }

    @Test
    void aTurnThatRanToolsAndEndsWithNoTextDeletesItsToolProgressDraft() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.toolProgress("subagent_spawn");
        sink.toolProgress("subagent_yield");

        sink.seal("");

        assertEquals(List.of("postMessage Working…\n• subagent_spawn",
                "editMessage Working…\n• subagent_spawn\n• subagent_yield", "deleteMessage " + f.postResult), f.calls);
    }

    @Test
    void aBlankSealOfADraftShowingReplyTextLeavesItAsItStood() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.update("Hel");

        sink.seal("");

        assertEquals(List.of("postMessage Hel"), f.calls, "no edit to an empty text");
    }

    @Test
    void aStopOfAnOffThreadTurnShowingOnlyToolProgressEditsThatDraftToTheNotice() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.toolProgress("web_search");

        sink.stop(NOTICE);
        sink.seal("late");

        assertEquals(List.of("postMessage Working…\n• web_search", "editMessage " + NOTICE), f.calls);
    }

    @Test
    void aStopTheTurnsOwnStopAnsweredEditsAToolProgressDraftToStopped() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.toolProgress("web_search");

        sink.stop(null);
        sink.seal("late");

        assertEquals(List.of("postMessage Working…\n• web_search", "editMessage Stopped."), f.calls);
    }

    @Test
    void aStopWhoseEditOfAToolProgressDraftFailsPostsTheNoticeInTheThread() {
        var f = new FakeSlacker();
        f.editResult = false; // Slack rate-limits chat.update
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.toolProgress("web_search");

        sink.stop(NOTICE);

        assertEquals(List.of("postMessage Working…\n• web_search", "editMessage " + NOTICE,
                "postFallback " + NOTICE + " in null"), f.calls);
    }

    @Test
    void aStopWithTokensNotYetShownOnAToolProgressDraftEditsThatDraftToTheNotice() {
        var f = new FakeSlacker();
        // The draft's throttle keeps the reply's first tokens back.
        var sink = new SlackStreamingSink("C1", null, null, f, 60_000L);
        sink.begin();
        sink.toolProgress("web_search");
        sink.update("Hel");

        sink.stop(NOTICE);

        assertEquals(List.of("postMessage Working…\n• web_search", "editMessage " + NOTICE), f.calls);
    }

    @Test
    void aStopAfterAToolProgressEditFailedEditsTheDraftAsItStillReads() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, null, f, 0L);
        sink.begin();
        sink.toolProgress("web_search");
        f.editResult = false; // the next edit is rate-limited, so the draft keeps reading "• web_search"
        sink.toolProgress("read_file");
        f.editResult = true;

        sink.stop(NOTICE);

        assertEquals(List.of("postMessage Working…\n• web_search", "editMessage Working…\n• web_search\n• read_file",
                "editMessage " + NOTICE), f.calls);
    }

    // --- JF-1272: a Slack call that throws is handled as one that failed, never made again by every later token ---

    private static final IllegalStateException UNREADABLE = new IllegalStateException("unreadable response");

    /** Hands {@code token} to the sink as {@code LlmProvider.deliver} does, which logs a throw and goes on; true if it threw. */
    private static boolean deliver(SlackStreamingSink sink, String token) {
        try {
            sink.update(token);
            return false;
        } catch (IllegalStateException e) {
            assertSame(UNREADABLE, e);
            return true;
        }
    }

    /** Runs {@code body} with the wall clock at {@code millis} past an arbitrary epoch, so a throttle is crossed exactly. */
    private static void at(long millis, Runnable body) {
        AppClock.runWith(Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L + millis), ZoneOffset.UTC), body);
    }

    @Test
    void aDraftPostThatThrowsIsNotMadeAgainByLaterTokensAndTheSealPostsTheReplyOnce() {
        var f = new FakeSlacker();
        f.postFailure = UNREADABLE;
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();

        var threw = List.of(deliver(sink, "Hel"), deliver(sink, "lo"), deliver(sink, " world"));
        sink.seal("Hello world");

        assertEquals(List.of(true, false, false), threw);
        assertEquals(List.of("postMessage Hel", "postFallback Hello world in null"), f.calls);
    }

    @Test
    void aDraftEditThatThrowsEndsTheLiveEditsAndTheSealStillMakesTheFinalEdit() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();

        var threw = new ArrayList<Boolean>();
        threw.add(deliver(sink, "Hel"));
        f.editFailure = UNREADABLE;
        threw.add(deliver(sink, "lo"));
        threw.add(deliver(sink, " world"));
        f.editFailure = null;
        sink.seal("Hello world");

        assertEquals(List.of(false, true, false), threw);
        assertEquals(List.of("postMessage Hel", "editMessage Hello", "editMessage Hello world"), f.calls);
    }

    @Test
    void aStreamStartThatThrowsIsNotMadeAgainAndTheSealPostsTheReplyOnce() {
        var f = new FakeSlacker();
        f.startFailure = UNREADABLE;
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();

        var threw = List.of(deliver(sink, "Hel"), deliver(sink, "lo"));
        sink.seal("Hello");

        assertEquals(List.of(true, false), threw);
        assertEquals(List.of("startStream Hel", "postFallback Hello in 1700.0"), f.calls);
    }

    @Test
    void aStreamAppendThatThrowsWaitsOutTheThrottleAndTheStreamGoesOnOnceSlackAnswers() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 500L);
        var threw = new ArrayList<Boolean>();
        at(0, sink::begin);
        at(0, () -> threw.add(deliver(sink, "Hel")));
        f.appendFailure = UNREADABLE;
        at(500, () -> threw.add(deliver(sink, "lo")));
        at(600, () -> threw.add(deliver(sink, " wor")));
        at(999, () -> threw.add(deliver(sink, "ld")));
        f.appendFailure = null;
        at(1000, () -> threw.add(deliver(sink, "!")));
        at(1000, () -> sink.seal("Hello world!"));

        assertEquals(List.of(false, true, false, false, false), threw);
        assertEquals(List.of("startStream Hel", "appendStream lo", "appendStream lo world!",
                "stopStream 1700000000.0001"), f.calls);
    }

    @ParameterizedTest(name = "throws={0}")
    @ValueSource(booleans = {false, true})
    void aStreamAppendThatFailsSlowlyWaitsAWholeThrottleFromWhenItReturned(boolean throwsInstead) {
        var f = new FakeSlacker();
        var clock = new SteppedClock();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 500L);
        var threw = new ArrayList<Boolean>();
        var beforeSeal = new ArrayList<String>();
        AppClock.runWith(clock, () -> {
            sink.begin();
            threw.add(deliver(sink, "Hel"));
            // An append that hangs until a timeout, then fails or throws.
            f.whileAppending = () -> clock.advance(10_000);
            if (throwsInstead) f.appendFailure = UNREADABLE;
            else f.appendRefusal = "ratelimited";
            clock.advance(500);
            threw.add(deliver(sink, "lo"));
            f.whileAppending = null;
            f.appendFailure = null;
            f.appendRefusal = null;
            clock.advance(499);
            threw.add(deliver(sink, " wor"));
            clock.advance(1);
            threw.add(deliver(sink, "ld"));
            beforeSeal.addAll(f.calls);
            sink.seal("Hello world");
        });

        assertEquals(List.of(false, throwsInstead, false, false), threw);
        // Before the seal, so the retry a whole throttle after the failed append returned is the token's, not the seal's.
        assertEquals(List.of("startStream Hel", "appendStream lo", "appendStream lo world"), beforeSeal);
        assertEquals(List.of("startStream Hel", "appendStream lo", "appendStream lo world",
                "stopStream 1700000000.0001"), f.calls);
    }

    @Test
    void aSlowAppendThatSucceedsKeepsTheThrottleCountedFromItsStart() {
        var f = new FakeSlacker();
        var clock = new SteppedClock();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 500L);
        var beforeSeal = new ArrayList<String>();
        AppClock.runWith(clock, () -> {
            sink.begin();
            sink.update("Hel");
            f.whileAppending = () -> clock.advance(300);
            clock.advance(500);
            sink.update("lo");
            clock.advance(199);
            sink.update(" wor");
            clock.advance(1);
            sink.update("ld");
            beforeSeal.addAll(f.calls);
            sink.seal("Hello world");
        });

        assertEquals(List.of("startStream Hel", "appendStream lo", "appendStream  world"), beforeSeal);
        assertEquals(List.of("startStream Hel", "appendStream lo", "appendStream  world",
                "stopStream 1700000000.0001"), f.calls);
    }

    @Test
    void aToolProgressPostThatThrowsIsLoggedNotRethrownEndsTheLiveDraftAndTheSealPostsTheReplyOnce() {
        var f = new FakeSlacker();
        f.postFailure = UNREADABLE;
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();

        var warnings = EventLogger.captureForTest(() -> sink.toolProgress("web_search"));
        f.postFailure = null;
        var threw = List.of(deliver(sink, "Hel"), deliver(sink, "lo"));
        sink.seal("Hello");

        assertEquals(List.of(DRAFT_CALL_FAILED), warnings(warnings));
        assertEquals(List.of(false, false), threw);
        assertEquals(List.of("postMessage Working…\n• web_search", "postFallback Hello in null"), f.calls);
    }

    @Test
    void aToolProgressEditThatThrowsIsLoggedNotRethrownEndsTheLiveDraftAndTheSealStillMakesTheFinalEdit() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", null, "U1", f, 0L);
        sink.begin();

        sink.toolProgress("web_search");
        f.editFailure = UNREADABLE;
        var warnings = EventLogger.captureForTest(() -> sink.toolProgress("read_file"));
        f.editFailure = null;
        var threw = List.of(deliver(sink, "Hel"), deliver(sink, "lo"));
        sink.seal("Hello");

        assertEquals(List.of(DRAFT_CALL_FAILED), warnings(warnings));
        assertEquals(List.of(false, false), threw);
        assertEquals(List.of("postMessage Working…\n• web_search", "editMessage Working…\n• web_search\n• read_file",
                "editMessage Hello"), f.calls);
    }

    // --- JF-1388: a Slack call that throws in the seal, the error notice or a status line counts as one that failed ---

    private static final String DRAFT_CALL_FAILED =
            "Slack draft postMessage or editMessage failed: java.lang.IllegalStateException: unreadable response";

    @Test
    void aStreamAppendThatThrowsAtTheSealStillStopsTheStreamPostsItsTextClearsTheStatusAndUploadsTheLinkedFile() {
        var agent = AgentService.create("slack-seal-append-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "annealing.md", "# Annealing");
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 500L, agent.name);
        at(0, sink::begin);
        at(0, () -> sink.update("Hel"));
        at(100, () -> sink.update("lo"));
        f.appendFailure = UNREADABLE;

        var warnings = EventLogger.captureForTest(() -> at(100, () -> sink.seal("Saved as [annealing.md](annealing.md).")));

        assertEquals(List.of("startStream Hel", "appendStream lo", "stopStream 1700000000.0001",
                "postFallback lo in 1700.0"), f.calls);
        assertEquals(List.of("is typing...", ""), f.statuses);
        assertEquals(List.of("annealing.md"), f.uploaded);
        assertEquals(List.of(failed("appendStream")), warnings(warnings));
    }

    @Test
    void aDraftSealEditThatThrowsPostsTheReplyInPlaceOfTheDraftUploadsTheLinkedFileAndClearsTheStatus() {
        var agent = AgentService.create("slack-seal-edit-agent", "openrouter", "gpt-4.1");
        AgentService.writeWorkspaceFile(agent.name, "annealing.md", "# Annealing");
        var f = new FakeSlacker();
        // A thread with no recipient: the status line shows, and the reply streams as a draft.
        var sink = new SlackStreamingSink("C1", "1700.0", null, f, 0L, agent.name);
        sink.begin();
        sink.update("Hel");
        f.editFailure = UNREADABLE;
        var reply = "Saved as [annealing.md](annealing.md).";

        var warnings = EventLogger.captureForTest(() -> sink.seal(reply));

        var formatted = SlackMarkdownFormatter.format(reply);
        assertEquals(List.of("postMessage Hel", "editMessage " + formatted, "postFallback " + formatted + " in 1700.0",
                "deleteMessage 1700000099.0001"), f.calls);
        assertEquals(List.of("is typing...", ""), f.statuses);
        assertEquals(List.of("annealing.md"), f.uploaded);
        assertEquals(List.of(failed("editMessage")), warnings(warnings));
    }

    @Test
    void aStreamAppendThatThrowsInTheErrorNoticeStillStopsTheStreamPostsTheNoticeAndClearsTheStatus() {
        var notice = errorNotice();
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        sink.update("Hel");
        f.appendFailure = UNREADABLE;

        var warnings = EventLogger.captureForTest(() -> sink.errorFallback(new RuntimeException("boom")));

        // The stream renders Markdown, a post mrkdwn.
        assertEquals(List.of("startStream Hel", "appendStream \n\n" + notice.replace("*", "**"),
                "stopStream 1700000000.0001", "postFallback " + notice + " in 1700.0"), f.calls);
        assertEquals(List.of("is typing...", ""), f.statuses);
        assertEquals(List.of("Streaming error: boom", failed("appendStream")), warnings(warnings));
    }

    @Test
    void aStatusLineThatThrowsIsLoggedAndTheCompactionNoticeAndTheSealGoOn() {
        var f = new FakeSlacker();
        var sink = new SlackStreamingSink("C1", "1700.0", "U1", f, 0L);
        sink.begin();
        f.statusFailure = UNREADABLE;

        var warnings = EventLogger.captureForTest(() -> {
            sink.compacting("Compacting this conversation (~182k tokens)…");
            sink.update("Hel");
            sink.seal("Hel");
        });

        assertEquals(List.of("is typing...", "is compacting this conversation (~182k tokens)...", ""), f.statuses);
        assertEquals(List.of("startStream Hel", "stopStream 1700000000.0001"), f.calls);
        assertEquals(List.of(failed("setStatus"), failed("setStatus")),
                warnings(warnings));
    }

    private static String failed(String call) {
        return "Slack " + call + " failed: java.lang.IllegalStateException: unreadable response";
    }

    private static List<String> warnings(List<EventLogger.Captured> logged) {
        return logged.stream().filter(e -> "WARN".equals(e.level())).map(EventLogger.Captured::message).toList();
    }

    /** The notice an error posts, as a sink with nothing streamed posts it. */
    private static String errorNotice() {
        var f = new FakeSlacker();
        new SlackStreamingSink("C1", null, "U1", f, 0L).errorFallback(new RuntimeException("boom"));
        return f.fallbackPosts.getFirst();
    }

    /** A clock the test moves by hand, and a slow fake call moves while it runs; bound through {@link AppClock#runWith}. */
    private static final class SteppedClock extends Clock {
        private volatile Instant now = Instant.ofEpochMilli(1_700_000_000_000L);

        void advance(long millis) {
            now = now.plusMillis(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
