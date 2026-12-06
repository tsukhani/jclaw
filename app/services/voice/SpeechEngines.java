package services.voice;

import java.lang.ScopedValue.CallableOp;

/**
 * What a voice turn hears and speaks with: {@code stt} transcribes the utterance on the local ASR sidecar, and
 * {@code tts} speaks each reply sentence.
 */
public record SpeechEngines(Transcriber stt, VoiceTurnSpeaker.Synthesizer tts) {

    private static final ScopedValue<SpeechEngines> STUBS_FOR_TEST = ScopedValue.newInstance();

    @FunctionalInterface
    public interface Transcriber {
        String transcribe(byte[] wav);
    }

    /** {@code production}, unless a test bound stubs on this thread with {@link #callWithStubsForTest}. */
    public static SpeechEngines orStubs(SpeechEngines production) {
        return STUBS_FOR_TEST.orElse(production);
    }

    /** {@link #orStubs} for speech that hears nothing: {@code production}, or the synthesizer a test bound. */
    public static VoiceTurnSpeaker.Synthesizer ttsOrStub(VoiceTurnSpeaker.Synthesizer production) {
        return STUBS_FOR_TEST.isBound() ? STUBS_FOR_TEST.get().tts() : production;
    }

    /**
     * Test seam: a voice turn run on this thread inside {@code body} transcribes and speaks with {@code stubs}, so it
     * starts no ASR or TTS sidecar. {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T, X extends Throwable> T callWithStubsForTest(SpeechEngines stubs, CallableOp<T, X> body) throws X {
        return ScopedValue.where(STUBS_FOR_TEST, stubs).call(body);
    }
}
