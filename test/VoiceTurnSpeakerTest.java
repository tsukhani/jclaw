import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.tts.TtsEngine;
import services.tts.TtsRouter;
import services.voice.VoiceTurnSpeaker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Characterization tests for the speaking half of a voice turn (JCLAW-869).
 *
 * <p>These pin behavior that was arrived at by fixing real bugs, so that the
 * decomposition out of {@code VoiceController.runTurn} — and anything later —
 * has something to fail against. Each test names the failure it guards.
 *
 * <p>Written against {@link VoiceTurnSpeaker} rather than through {@code runTurn},
 * which {@code ChannelTurnStopTest} drives: here each sentence's synthesis can fail
 * on demand without a model turn around it.
 */
class VoiceTurnSpeakerTest extends UnitTest {

    /** Collects frames instead of writing them to a socket. */
    private static final class RecordingSink implements VoiceTurnSpeaker.Sink {
        final List<Map<String, Object>> frames = new ArrayList<>();
        boolean open = true;

        @Override public boolean isOpen() {
            return open;
        }

        @Override public void send(Map<String, Object> frame) {
            frames.add(frame);
        }

        List<String> types() {
            return frames.stream().map(f -> String.valueOf(f.get("type"))).toList();
        }

        List<String> texts() {
            return frames.stream().filter(f -> "reply".equals(f.get("type")))
                    .map(f -> String.valueOf(f.get("text"))).toList();
        }
    }

    private static TtsRouter.Spoken audio() {
        return new TtsRouter.Spoken(new byte[] {1, 2, 3}, TtsEngine.SIDECAR, false);
    }

    private static LinkedBlockingQueue<String> queueOf(String... sentences) {
        var q = new LinkedBlockingQueue<String>();
        for (var s : sentences) q.offer(s);
        q.offer(VoiceTurnSpeaker.END_OF_TURN);
        return q;
    }

    private static void ignoreFirstAudio(long unusedSynthMs) {
        // Stands in for the controller's time-to-first-audio record, which these tests do not check.
    }

    /** How long a test's speaker waits on a silent stream, in place of 10 minutes. */
    private static final Duration BACKSTOP = Duration.ofMillis(200);

    @Test
    void emitsReplyTextBeforeTheAudioItDescribes() {
        // JCLAW-860: audio used to be synthesized first and the text emitted only on
        // success, so a TTS failure silently discarded a reply the model had already
        // produced. Text must lead, per sentence.
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> audio());

        boolean ended = speaker.speakAll(queueOf("Hello there."), VoiceTurnSpeakerTest::ignoreFirstAudio);

        assertTrue(ended);
        assertEquals(List.of("reply", "audio"), sink.types());
    }

    @Test
    void keepsStreamingTextWhenSynthesisFails() {
        // A dead TTS engine must degrade the turn to transcript-only, not end it and
        // not raise — the caller's handler turns a throw into an `error` frame, which
        // the client treats as fatal and tears the whole session down.
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> {
            throw new RuntimeException("engine down");
        });

        boolean ended = speaker.speakAll(queueOf("First.", "Second."), VoiceTurnSpeakerTest::ignoreFirstAudio);

        assertTrue(ended); // the turn still finished, so turn_complete is still owed
        assertEquals(List.of("reply", "reply"), sink.types());
        assertEquals(0, speaker.chunksSent());
        assertTrue(speaker.degraded());
    }

    @Test
    void latchesDegradationSoADeadEngineIsReportedOncePerTurn() {
        // Every utterance after the first fails identically; logging per sentence
        // buries the one line that matters. The latch is observable via degraded().
        var attempts = new AtomicInteger();
        var speaker = new VoiceTurnSpeaker(new RecordingSink(), 7, new AtomicBoolean(), _ -> {
            attempts.incrementAndGet();
            throw new RuntimeException("engine down");
        });

        speaker.speakAll(queueOf("One.", "Two.", "Three."), VoiceTurnSpeakerTest::ignoreFirstAudio);

        assertEquals(3, attempts.get()); // still tried each one — only the log latches
        assertTrue(speaker.degraded());
    }

    @Test
    void reportsNotCompletedWhenCancelledSoNoTurnCompleteFollows() {
        // Barge-in: the operator spoke over the reply. A canceled turn must never
        // emit turn_complete, which would hand the floor back as if it had finished.
        var cancel = new AtomicBoolean(true);
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, cancel, _ -> audio());

        boolean ended = speaker.speakAll(queueOf("Hello."), VoiceTurnSpeakerTest::ignoreFirstAudio);

        assertFalse(ended);
        assertTrue(sink.frames.isEmpty());
    }

    @Test
    void stopsMidStreamWhenCancelledPartWay() {
        var cancel = new AtomicBoolean();
        var sink = new RecordingSink();
        // Cancel as soon as the first utterance has been spoken.
        var speaker = new VoiceTurnSpeaker(sink, 7, cancel, _ -> {
            cancel.set(true);
            return audio();
        });

        boolean ended = speaker.speakAll(queueOf("First.", "Second."), VoiceTurnSpeakerTest::ignoreFirstAudio);

        assertFalse(ended);
        // Text for the first sentence went out, but its audio did not: cancellation is
        // re-checked after synthesis precisely so stale audio never reaches the client.
        assertEquals(List.of("reply"), sink.types());
    }

    @Test
    void reportsNotCompletedWhenTheSocketClosed() {
        var sink = new RecordingSink();
        sink.open = false;
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> audio());

        assertFalse(speaker.speakAll(queueOf("Hello."), VoiceTurnSpeakerTest::ignoreFirstAudio));
        assertTrue(sink.frames.isEmpty());
    }

    @Test
    void growsTheReplyTextAcrossSentencesRatherThanReplacingIt() {
        // The client renders the reply frame as the whole reply so far, so each frame
        // has to carry the accumulated text, space-joined.
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> audio());

        speaker.speakAll(queueOf("First.", "Second."), VoiceTurnSpeakerTest::ignoreFirstAudio);

        assertEquals(List.of("First.", "First. Second."), sink.texts());
    }

    @Test
    void skipsChunksWithNothingSpeakableWithoutEndingTheTurn() {
        // Emoji-only chunks strip to nothing; they must not produce an empty reply
        // frame, burn a chunk index, or stop the turn.
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> audio());

        boolean ended = speaker.speakAll(queueOf("   ", "Real sentence."), VoiceTurnSpeakerTest::ignoreFirstAudio);

        assertTrue(ended);
        assertEquals(List.of("reply", "audio"), sink.types());
        assertEquals(1, speaker.chunksSent());
    }

    @Test
    void indexesAudioChunksFromZeroAndFiresFirstAudioOnce() {
        var sink = new RecordingSink();
        var firstAudioCalls = new AtomicInteger();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> audio());

        speaker.speakAll(queueOf("One.", "Two.", "Three."), _ -> firstAudioCalls.incrementAndGet());

        var indexes = sink.frames.stream().filter(f -> "audio".equals(f.get("type")))
                .map(f -> f.get("index")).toList();
        assertEquals(List.of(0, 1, 2), indexes);
        assertEquals(1, firstAudioCalls.get());
        assertEquals(3, speaker.chunksSent());
    }

    @Test
    void marksAudioWithTheEngineThatActuallySpoke() {
        // JCLAW-861: a fallback engine's audio must be identifiable on the wire rather
        // than passed off as the operator's chosen engine.
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(),
                _ -> new TtsRouter.Spoken(new byte[] {9}, TtsEngine.JVM, true));

        speaker.speakAll(queueOf("Hello."), VoiceTurnSpeakerTest::ignoreFirstAudio);

        var frame = sink.frames.stream().filter(f -> "audio".equals(f.get("type"))).findFirst().orElseThrow();
        assertEquals(TtsEngine.JVM.id(), frame.get("engine"));
        assertTrue((Boolean) frame.get("degraded"));
    }

    @Test
    void treatsAnEmptyStreamAsACompletedTurn() {
        // The model produced nothing speakable; the turn still ended properly and the
        // floor goes back to the mic.
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> audio());

        assertTrue(speaker.speakAll(queueOf(), VoiceTurnSpeakerTest::ignoreFirstAudio));
        assertTrue(sink.frames.isEmpty());
    }

    @Test
    void aStreamSilentPastTheBackstopEndsTheTurnWithNothingSpoken() {
        // A stream that never ends must not hold the overlay's turn for good; turn_complete is still owed.
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> audio());
        var sentences = new LinkedBlockingQueue<String>();

        boolean ended = VoiceTurnSpeaker.callWithBackstopForTest(BACKSTOP,
                () -> speaker.speakAll(sentences, VoiceTurnSpeakerTest::ignoreFirstAudio));

        assertTrue(ended);
        assertEquals(List.of(), sink.frames);
    }

    @Test
    void aStreamQueuedBehindAnotherTurnWaitsPastTheBackstopForItsReply() throws Exception {
        // JF-702: the reply of an utterance that waits behind a turn the overlay did not start is that whole turn
        // away; the backstop ending it there left the reply saved and never spoken.
        var sink = new RecordingSink();
        var speaker = new VoiceTurnSpeaker(sink, 7, new AtomicBoolean(), _ -> audio());
        var sentences = new LinkedBlockingQueue<String>();
        sentences.offer(VoiceTurnSpeaker.QUEUED);
        var speaking = Thread.currentThread();
        var lateFailure = new AtomicReference<Throwable>();
        var late = Thread.ofVirtual().start(() -> {
            // The reply comes only once the speaker has read the marker and waits with no timeout, which no backstop
            // ends; a wait with any timeout parks TIMED_WAITING and never lets it through.
            try {
                AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                    assertEquals(List.of(), List.copyOf(sentences), "the speaker never read the queued marker");
                    assertEquals(Thread.State.WAITING, speaking.getState(),
                            "the speaker is not waiting untimed for the reply");
                });
            } catch (Throwable t) {
                lateFailure.set(t);
            }
            sentences.offer("Here it is.");
            sentences.offer(VoiceTurnSpeaker.END_OF_TURN);
        });

        boolean ended = VoiceTurnSpeaker.callWithBackstopForTest(BACKSTOP,
                () -> speaker.speakAll(sentences, VoiceTurnSpeakerTest::ignoreFirstAudio));
        late.join();

        assertNull(lateFailure.get());
        assertTrue(ended);
        assertEquals(List.of("reply", "audio"), sink.types());
        assertEquals(List.of("Here it is."), sink.texts());
    }
}
