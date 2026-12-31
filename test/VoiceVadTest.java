import com.k2fsa.sherpa.onnx.Vad;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.voice.PcmWindower;
import services.voice.SherpaNative;
import services.voice.VoiceVad;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link VoiceVad} over sherpa's native detector and the real Silero model, which a checkout holds only once voice mode
 * has fetched it: a checkout without it skips this class, since constructing a {@link VoiceVad} there would download it.
 * The fixture is 3.2 s of 16 kHz mono speech, synthesized with Kokoro-82M (Apache-2.0): two sentences, and a pause
 * between them.
 */
class VoiceVadTest extends UnitTest {

    private static final int WAV_HEADER_BYTES = 44;
    private static final int ROUNDS = 5;
    /** About a second, in which the round's last segment of speech finishes. */
    private static final int SILENT_WINDOWS = 32;

    private final String nativePath = System.getProperty(SherpaNative.NATIVE_PATH);

    @AfterEach
    void putBackTheNativePath() {
        if (nativePath == null) System.clearProperty(SherpaNative.NATIVE_PATH);
        else System.setProperty(SherpaNative.NATIVE_PATH, nativePath);
    }

    @Test
    void roundsOfSpeechLeaveNoSegmentQueuedInNativeMemory() throws Exception {
        assumeTrue(Files.isRegularFile(Play.applicationPath.toPath().resolve("data/voice-models/silero_vad.onnx")),
                "data/voice-models/ holds no Silero model");
        var round = speechThenSilence();
        var speechWindows = new int[1];

        try (var detector = new VoiceVad()) {
            var windower = new PcmWindower(VoiceVad.WINDOW);
            for (var i = 0; i < ROUNDS; i++) {
                windower.accept(round, round.length, window -> {
                    if (detector.isSpeech(window)) speechWindows[0]++;
                });
            }

            assertEquals(461, speechWindows[0], "the windows heard as speech when the queue was left to grow");
            assertEquals(0, queuedSegments(detector));
        }
    }

    private static byte[] speechThenSilence() throws IOException {
        var wav = Files.readAllBytes(Play.applicationPath.toPath().resolve("test/voice-vad-speech.wav"));
        var pcm = Arrays.copyOfRange(wav, WAV_HEADER_BYTES, wav.length);
        return Arrays.copyOf(pcm, pcm.length + SILENT_WINDOWS * VoiceVad.WINDOW * Short.BYTES);
    }

    /** Empties sherpa's queue to count it: its API has no size. */
    private static int queuedSegments(VoiceVad detector) throws ReflectiveOperationException {
        var field = VoiceVad.class.getDeclaredField("vad");
        field.setAccessible(true);
        var vad = (Vad) field.get(detector);
        var segments = 0;
        while (!vad.empty()) {
            vad.pop();
            segments++;
        }
        return segments;
    }
}
