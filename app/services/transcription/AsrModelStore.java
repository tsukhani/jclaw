package services.transcription;

import org.jspecify.annotations.Nullable;
import services.EventLogger;

import java.util.Arrays;
import java.util.Map;

/**
 * Settings-facing status/provisioning for ASR models (JCLAW-650), backed by
 * the sidecar's host-relevant engine instead of the retired ggml downloads:
 * the artifact the Download button fetches is now the one the host actually
 * runs — an mlx-community snapshot on Apple silicon, Systran CT2 weights on
 * CUDA/CPU hosts. Keeps {@code WhisperModelManager}'s status contract
 * (state/bytes/error) so the Settings frontend is unchanged.
 */
public final class AsrModelStore extends ModelPrefetchStore<AsrModelStore.Status> {

    public record Status(State state, long bytesDownloaded, long totalBytes,
                         @Nullable String engine, @Nullable String error) {}

    private static final AsrModelStore INSTANCE = new AsrModelStore();

    private AsrModelStore() {}

    /** Test-only: clear prefetch state so tests don't bleed. */
    public static void resetForTest() {
        INSTANCE.resetPrefetchState();
    }

    /**
     * Status of every known model in ONE sidecar round trip. Hosts without
     * the sidecar prerequisite (uv) report {@link State#UNAVAILABLE} with an
     * actionable reason instead of failing the whole Settings page.
     */
    public static Map<String, Status> statusAll() {
        return INSTANCE.statusOf(Arrays.stream(AsrModel.values()).map(AsrModel::id).toList(), "ASR", "ASR sidecar",
                ids -> new AsrSidecarClient().asrModels(ids));
    }

    /** Folds in the ASR size denominator: {@code approxSizeMb} from the model
     *  the id maps to, as the Settings progress total. */
    @Override
    protected Status buildStatus(String key, State state, long bytesDownloaded,
                                 @Nullable String engine, @Nullable String error) {
        long totalBytes = (long) AsrModel.byId(key).orElseThrow().approxSizeMb() * 1024 * 1024;
        return new Status(state, bytesDownloaded, totalBytes, engine, error);
    }

    /** Kick a background prefetch of the HOST engine's weights; single-flight
     *  per model id. */
    public static void prefetch(AsrModel model) {
        INSTANCE.startPrefetch(model.id(), id -> {
            new AsrSidecarClient().asrPrefetch(id);
            EventLogger.info("transcription",
                    "ASR model %s prefetched for the host engine".formatted(id));
        });
    }
}
