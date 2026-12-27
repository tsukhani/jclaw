import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.voice.SpeechDetector;
import services.voice.TurnEndpointer;
import services.voice.VoiceSession;
import services.voice.VoiceVad;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/**
 * {@link VoiceSession} as the overlay's mic stream drives it: each window is {@link VoiceVad#WINDOW} samples of one
 * value, speech where it is positive, so the WAV an utterance or an interim transcript gets says which windows it holds.
 * At 32 ms a window, speech opens an utterance at its third window, three silent windows end it, and it is kept only
 * if its speech spans {@link #MIN_UTTERANCE_MS}.
 */
class VoiceSessionTest extends UnitTest {

    private static final long MIN_UTTERANCE_MS = 5 * VoiceVad.WINDOW_MS;
    private static final int PREROLL_WINDOWS = 4;
    private static final long INTERIM_EVERY_MS = 2 * VoiceVad.WINDOW_MS;

    @Test
    void speechExactlyTheMinimumLongIsAnUtteranceThatOpensWithItsPreRollAndOnset() {
        var recorder = new Recorder();
        try (var session = new VoiceSession(new SignDetector(), endpointer(), PREROLL_WINDOWS, recorder)) {
            feed(session, -1, -2, 3, 4, 5, 6, 7, 8, -9, -10, -11);
        }

        assertEquals(List.of("speech start", "utterance [-1, -2, 3, 4, 5, 6, 7, 8, -9, -10]"), recorder.events,
                "the window that ends the utterance is left out of it");
    }

    @Test
    void speechOneWindowShortOfTheMinimumIsDiscardedOnceAndNeverAnswered() {
        var recorder = new Recorder();
        try (var session = new VoiceSession(new SignDetector(), endpointer(), PREROLL_WINDOWS, recorder)) {
            feed(session, -1, -2, 3, 4, 5, 6, 7, -8, -9, -10);
            feed(session, silence(11, 30));
        }

        assertEquals(List.of("speech start", "discarded"), recorder.events);
    }

    @Test
    void aDiscardedBurstSendsNoInterimTranscriptOnceItEnds() {
        var recorder = new Recorder();
        try (var session = new VoiceSession(new SignDetector(), endpointer(), PREROLL_WINDOWS, recorder, recorder,
                INTERIM_EVERY_MS)) {
            feed(session, -1, -2, 3, 4, 5, -6, -7, -8);
            feed(session, silence(9, 30));
        }

        assertEquals(List.of("speech start", "interim [-1, -2, 3, 4, 5, -6, -7]", "discarded"), recorder.events);
    }

    @Test
    void theUtteranceAfterADiscardedBurstOpensWithItsOwnPreRollAndOnset() {
        var recorder = new Recorder();
        try (var session = new VoiceSession(new SignDetector(), endpointer(), PREROLL_WINDOWS, recorder)) {
            feed(session, -1, -2, 3, 4, 5, -6, -7, -8);
            feed(session, -9, -10, 11, 12, 13, 14, 15, 16, 17, 18, -19, -20, -21);
        }

        assertEquals(List.of("speech start", "discarded", "speech start",
                "utterance [-9, -10, 11, 12, 13, 14, 15, 16, 17, 18, -19, -20]"), recorder.events);
    }

    @Test
    void closingTheSessionClosesItsDetector() {
        var detector = new SignDetector();
        try (var _ = new VoiceSession(detector, endpointer(), PREROLL_WINDOWS, new Recorder())) {
            assertFalse(detector.closed);
        }

        assertTrue(detector.closed);
    }

    private static TurnEndpointer endpointer() {
        return new TurnEndpointer(2 * VoiceVad.WINDOW_MS, 3 * VoiceVad.WINDOW_MS, 3 * VoiceVad.WINDOW_MS,
                MIN_UTTERANCE_MS, TurnEndpointer.ALWAYS_COMPLETE);
    }

    /** Silent windows {@code from} through {@code to}, each its negated position. */
    private static int[] silence(int from, int to) {
        return IntStream.rangeClosed(from, to).map(position -> -position).toArray();
    }

    /** Streams one window per value, as the browser streams the mic. */
    private static void feed(VoiceSession session, int... windows) {
        var pcm = pcm(Arrays.stream(windows).boxed().toList());
        session.onPcm(pcm, pcm.length);
    }

    /** Little-endian PCM16, {@link VoiceVad#WINDOW} samples of each value; small values survive the float round trip. */
    private static byte[] pcm(List<Integer> windows) {
        var out = new ByteArrayOutputStream();
        for (int value : windows) {
            IntStream.range(0, VoiceVad.WINDOW).forEach(_ -> {
                out.write(value & 0xFF);
                out.write((value >> 8) & 0xFF);
            });
        }
        return out.toByteArray();
    }

    /** The value of each window {@code wav} holds, once it is checked to hold exactly those windows, each whole. */
    private static List<Integer> windows(byte[] wav) {
        var values = new ArrayList<Integer>();
        for (int at = 44; at + 1 < wav.length; at += 2 * VoiceVad.WINDOW) {
            values.add((int) (short) ((wav[at + 1] << 8) | (wav[at] & 0xFF)));
        }
        assertArrayEquals(VoiceSession.wrapWav(pcm(values)), wav, "a WAV of whole windows " + values);
        return values;
    }

    /** Hears speech in a window of positive samples, as {@link #feed} writes one. */
    private static final class SignDetector implements SpeechDetector {
        boolean closed;

        @Override
        public boolean isSpeech(float[] window) {
            return window[0] > 0;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** Each turn boundary and interim transcript the session reports, in order, with the windows it carries. */
    private static final class Recorder implements VoiceSession.Listener, VoiceSession.Partial {
        final List<String> events = new ArrayList<>();

        @Override
        public void onSpeechStart() {
            events.add("speech start");
        }

        @Override
        public void onUtterance(byte[] wav) {
            events.add("utterance " + windows(wav));
        }

        @Override
        public void onSpeechDiscarded() {
            events.add("discarded");
        }

        @Override
        public void onInterim(byte[] wav) {
            events.add("interim " + windows(wav));
        }
    }
}
