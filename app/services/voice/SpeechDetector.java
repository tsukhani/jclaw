package services.voice;

/** Labels each {@link VoiceVad#WINDOW}-sample window of the mic stream as speech or not, for {@link VoiceSession}. */
public interface SpeechDetector extends AutoCloseable {

    /** Whether speech is heard as of {@code window}: mono float PCM in [-1, 1] at {@link VoiceVad#SAMPLE_RATE}. */
    boolean isSpeech(float[] window);

    @Override
    void close();
}
