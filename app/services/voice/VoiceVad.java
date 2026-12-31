package services.voice;

import com.google.errorprone.annotations.MustBeClosed;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;
import play.Play;
import services.ConfigService;
import services.EventLogger;
import utils.PinnedDownload;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

/**
 * JVM-native voice-activity detection (JCLAW-797) via the sherpa-onnx Silero
 * VAD — the same in-process ONNX stack already on the classpath for the
 * JCLAW-793 TTS engine, so this adds no dependency and no sidecar hop. Feeds
 * {@link #WINDOW}-sample, 16&nbsp;kHz mono frames and reports whether the model
 * currently hears speech; {@link TurnEndpointer} layers the adaptive-silence
 * turn logic on top.
 *
 * <p>The Silero weights ({@code silero_vad.onnx}, 644&nbsp;KB) are downloaded to
 * {@code data/voice-models/} on first construction, and checked against a pinned
 * SHA-256 on every one. Not thread-safe: sherpa's {@code Vad} holds streaming
 * state, so hold one instance per voice session.
 *
 * <p>This is the speech-signal source for the JCLAW-795 Tier-1 cascade; it is
 * driven by a live continuous audio stream in JCLAW-799.
 */
public final class VoiceVad implements SpeechDetector {

    /** Silero operates on fixed 512-sample windows at 16 kHz (~32 ms). */
    public static final int WINDOW = 512;
    /** Required input sample rate. Callers must resample the mic to this. */
    public static final int SAMPLE_RATE = 16_000;
    /** Per-window duration in ms — the timestamp step for {@link TurnEndpointer}. */
    public static final long WINDOW_MS = 1000L * WINDOW / SAMPLE_RATE;

    private static final String MODEL_FILE = "silero_vad.onnx";
    private static final String DEFAULT_MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx";
    private static final String MODEL_SHA256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6";
    /** The pinned file's length, so the download cap too: a longer body cannot be that file. */
    public static final long MODEL_BYTES = 643_854;
    /** Where the weights live, relative to the application root; application.conf keeps a test JVM's apart. */
    public static final String MODEL_DIR_PROPERTY = "jclaw.voiceModels.path";

    private final Vad vad;

    @MustBeClosed
    public VoiceVad() {
        var model = ensureModel();
        var threshold = configFloat("voice.vad.threshold", 0.5f);
        var silero = SileroVadModelConfig.builder()
                .setModel(model.toString())
                .setThreshold(threshold)
                // Keep sherpa's own hysteresis minimal — TurnEndpointer owns the
                // adaptive silence, so the VAD should report near-raw per-window
                // speech state rather than smoothing the tail itself.
                .setMinSilenceDuration(0.05f)
                .setMinSpeechDuration(0.05f)
                .setWindowSize(WINDOW)
                .setMaxSpeechDuration(20f)
                .build();
        var config = VadModelConfig.builder()
                .setSileroVadModelConfig(silero)
                .setSampleRate(SAMPLE_RATE)
                .setNumThreads(1)
                .setProvider("cpu")
                .setDebug(false)
                .build();
        this.vad = SherpaNative.load(() -> new Vad(config));
    }

    /**
     * Feed one {@link #WINDOW}-sample frame; returns whether speech is currently
     * detected. Samples are mono float PCM in [-1, 1] at {@link #SAMPLE_RATE}.
     */
    @Override
    public boolean isSpeech(float[] window) {
        vad.acceptWaveform(window);
        // sherpa queues each finished segment with its samples, off-heap, until something takes it.
        if (!vad.empty()) vad.clear();
        return vad.isSpeechDetected();
    }

    @Override
    public void close() {
        vad.release();
    }

    private static Path ensureModel() {
        var dir = Play.applicationPath.toPath()
                .resolve(Play.configuration.getProperty(MODEL_DIR_PROPERTY, "data/voice-models"));
        var url = ConfigService.get("voice.vad.modelUrl");
        var hint = ". voice.vad.modelUrl must serve the same file as " + DEFAULT_MODEL_URL
                + "; delete the setting to fetch it from there";
        if (url == null || url.isBlank()) {
            url = DEFAULT_MODEL_URL;
            hint = "";
        }
        try {
            return provision(dir, url, MODEL_SHA256);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to provision Silero VAD model: " + e.getMessage() + hint, e);
        }
    }

    /**
     * {@code dir}'s Silero weights, fetched from {@code url} unless the file there already hashes to {@code sha256}.
     * One that does not is deleted: sherpa ends the whole JVM on a model it cannot read, and no handler runs (JF-1782).
     * Synchronized, or one session could delete the file another has just fetched and is about to load.
     */
    public static synchronized Path provision(Path dir, String url, String sha256) throws IOException {
        var model = dir.resolve(MODEL_FILE);
        if (Files.isRegularFile(model)) {
            if (PinnedDownload.sha256(model).equals(sha256)) return model;
            EventLogger.warn("voice", "Deleting %s: it is not the speech-detection model JClaw pins".formatted(model));
            Files.delete(model);
        }
        Files.createDirectories(dir);
        EventLogger.info("voice", "Downloading the speech-detection model from " + url);
        var part = Files.createTempFile(dir, "silero-", ".part");
        try {
            PinnedDownload.fetch(url, sha256, MODEL_BYTES, part,
                    Duration.ofSeconds(ConfigService.getInt("voice.vad.downloadTimeoutSeconds", 600)));
            return Files.move(part, model, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private static float configFloat(String key, float dflt) {
        var v = ConfigService.get(key);
        if (v == null || v.isBlank()) return dflt;
        try {
            return Float.parseFloat(v.trim());
        } catch (NumberFormatException _) {
            return dflt;
        }
    }
}
