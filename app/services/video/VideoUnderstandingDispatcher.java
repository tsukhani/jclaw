package services.video;

import llm.LlmTypes.ModelInfo;
import models.Agent;
import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.EventLogger;
import services.Tx;
import services.video.FrameSampler.FrameSamplingException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Routes a video attachment to an interpretation strategy and returns the OpenAI-style content parts
 * to splice into the outgoing user message (JCLAW-224).
 *
 * <p>Capability-gated, mirroring transcription and image captioning: a chat model that supports video
 * natively ({@code supportsVideo}, from the provider's {@code input_modalities}) watches the clip
 * directly — we send the whole video as an OpenAI-compatible {@code video_url} part
 * ({@link VideoUrlAdapter}). Only when it can't does a configured dedicated video model
 * ({@code video.provider}/{@code video.model} in Settings → Video Interpretation) step in —
 * interpreting the clip in a separate call ({@link VideoInterpretationRouter}/{@link
 * VideoInterpretationClient}) whose prose is spliced back as a text part, so even a text-only chat
 * model gains video understanding. The interpretation strategy, in preference order:
 * <ol>
 *   <li>{@code supportsVideo} + clip within the inline size cap → {@link Strategy#NATIVE_VIDEO}
 *       ({@link VideoUrlAdapter}, the whole video as a {@code video_url}); an over-cap clip degrades
 *       to frames-as-images, or to what a model without vision gets when this one has none;</li>
 *   <li>else {@code supportsVision} → {@link Strategy#MULTI_IMAGE} ({@link MultiImageVideoAdapter},
 *       sampled frames as still images), falling back to the text summary if frame extraction fails
 *       (no ffmpeg / corrupt video);</li>
 *   <li>else {@link Strategy#TEXT_SUMMARY} ({@link TextSummaryVideoAdapter}, a captioned text
 *       summary).</li>
 * </ol>
 *
 * <p>Call this OUTSIDE any JPA transaction — NATIVE_VIDEO reads the file off disk, MULTI_IMAGE samples
 * frames (ffmpeg subprocess), and TEXT_SUMMARY additionally captions each frame and runs a summarize
 * call, none of which must hold a pooled DB connection. {@code VisionAudioAssembler.applyVideoForCapability}
 * is the orchestrator that runs this in its no-Tx phase and splices the result.
 */
public final class VideoUnderstandingDispatcher {

    private VideoUnderstandingDispatcher() {}

    /** The interpretation strategy chosen for a video, by the target model's capabilities. */
    public enum Strategy { NATIVE_VIDEO, MULTI_IMAGE, TEXT_SUMMARY }

    private static final String EVENT_CATEGORY = "video";

    /**
     * Lead-in for a dedicated-model interpretation spliced into the (often text-only) chat model's turn.
     * A bare "Video interpretation:" prefix read as user-pasted content, so a pedantic text model
     * disclaimed "I can't see videos" instead of relaying it. This mirrors the image-caption framing
     * ("auto-generated — you cannot ... directly") and adds an explicit do-not-disclaim steer, so the
     * chat model answers from the description as its own observation of the user's attached video.
     */
    static final String DEDICATED_INTERPRETATION_PREFIX =
            "[Video description (auto-generated): you cannot watch video directly, so a vision model "
            + "analyzed the video the user attached and produced the description below. Treat it as your "
            + "own observation of the video and answer the user from it — do not tell the user you cannot "
            + "see or process videos.]\n\n";

    /**
     * The content parts for {@code video} as {@code model}, the model the request goes to, is sent them: on a
     * conversation picked to another model, or in a routed turn, not {@code agent}'s own model, which is still the one
     * asked for a text summary's overview line.
     *
     * @param model as its provider lists it; null for one it does not list, which is sent the video as text
     * @param agent null writes a new summary without the overview, as for a model taking over from the agent's own
     */
    public static List<Map<String, Object>> dispatch(MessageAttachment video, @Nullable ModelInfo model,
                                                     @Nullable Agent agent) {
        if (video == null || !video.isVideo()) {
            throw new VideoAdapterException("not a video attachment");
        }
        var supportsVideo = model != null && model.supportsVideo();
        var supportsVision = model != null && model.supportsVision();

        // Rule 1 — the chat model the user picked is video-capable, so IT interprets the video. Send
        // the whole clip as a video_url part (the format video-capable models accept; validated live),
        // when it's small enough to inline. An over-cap clip would blow past provider body limits, so
        // it degrades to frames-as-images, which a model without vision, or an agent with its vision switched off, is
        // not sent (JF-1160).
        if (supportsVideo) {
            if (VideoUrlAdapter.isWithinInlineCap(video)) return nativeVideo(video);
            return supportsVision ? multiImageOrTextSummary(video, agent) : withoutVideo(video, false, agent);
        }

        return withoutVideo(video, supportsVision, agent);
    }

    /**
     * The whole clip as {@link #dispatch} sends it to {@code model}, or null when {@code model} takes no video or the clip
     * is over the inline cap: all an agent with video interpretation off is sent of a video (JF-1160).
     */
    public static @Nullable List<Map<String, Object>> wholeClipOrNull(MessageAttachment video,
                                                                      @Nullable ModelInfo model) {
        if (!video.isVideo()) throw new VideoAdapterException("not a video attachment");
        return model != null && model.supportsVideo() && VideoUrlAdapter.isWithinInlineCap(video)
                ? nativeVideo(video) : null;
    }

    /**
     * The parts {@link #dispatch} gives a chat model with neither video nor vision: the dedicated model's
     * interpretation, else the stored text summary, else a new summary of captioned frames, stored without the overview
     * line as one whose overview failed is: the overview is asked of the agent's own model, and a fallback is asked when
     * that model failed. A fallback without vision is sent these in place of the frames or clip its primary got
     * (JF-838).
     */
    public static List<Map<String, Object>> dispatchAsText(MessageAttachment video) {
        if (!video.isVideo()) throw new VideoAdapterException("not a video attachment");
        return withoutVideo(video, false, null);
    }

    /**
     * The parts {@link #dispatch} gives a chat model with vision but no video: the dedicated model's interpretation, else
     * sampled frames, else {@link #dispatchAsText}'s summary when no frame can be sampled. A fallback with vision but no
     * video is sent these in place of the clip its primary got (JF-852).
     */
    public static List<Map<String, Object>> dispatchAsFrames(MessageAttachment video) {
        if (!video.isVideo()) throw new VideoAdapterException("not a video attachment");
        return withoutVideo(video, true, null);
    }

    /** {@code agent} null asks no chat model for a summary's overview line. */
    private static List<Map<String, Object>> withoutVideo(MessageAttachment video, boolean supportsVision,
                                                          @Nullable Agent agent) {
        var interpreted = dedicatedInterpretationOrNull(video);
        if (interpreted != null) return interpreted;

        // Rule 5 — the chat model has vision → sampled frames as images. Rule 3 — no vision but an
        // Image Captioning provider is configured → caption each frame into a text summary. Rule 4 —
        // captioning also off → textSummary throws and the caller splices a "could not be interpreted"
        // note (so the model tells the user rather than the turn crashing).
        return supportsVision
                ? multiImageOrTextSummary(video, agent)
                : textSummary(video, agent);
    }

    /**
     * Rule 2 — the chat model can't do video → use the dedicated video model from Settings →
     * Video Interpretation (video.provider/video.model) if one is configured. It interprets the
     * clip in a separate call and we splice the prose back as a text part, so even a text-only
     * chat model gains video understanding. Null when none is configured or it failed (oversize,
     * config, HTTP), so the caller falls through to what the chat model itself can do.
     */
    private static @Nullable List<Map<String, Object>> dedicatedInterpretationOrNull(MessageAttachment video) {
        var dedicated = VideoInterpretationRouter.configuredService();
        if (dedicated.isEmpty()) return null;
        try {
            return dedicatedInterpretation(video, dedicated.get());
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY, "dedicated video model failed (%s); falling back to the chat model for attachment %s"
                    .formatted(e.getMessage(), video.uuid));
            return null;
        }
    }

    /**
     * The dedicated model's prose for the whole video as a single text part: the description stored on the attachment
     * when the configured {@code video.provider}/{@code video.model} wrote it, else a new interpretation, stored with the
     * model that wrote it over any earlier one (JF-1041).
     */
    private static List<Map<String, Object>> dedicatedInterpretation(MessageAttachment video, VideoInterpretationClient client) {
        var model = client.modelKey();
        var stored = storedInterpretation(video.id, model);
        if (stored != null) {
            EventLogger.info(EVENT_CATEGORY, "dedicated-video: stored %d chars reused, attachment=%s"
                    .formatted(stored.length(), video.uuid));
            return interpretationPart(stored);
        }
        var text = client.interpret(video);
        if (text == null || text.isBlank()) {
            throw new VideoAdapterException("dedicated video model returned no text");
        }
        EventLogger.info(EVENT_CATEGORY, "dedicated-video: %d chars, attachment=%s".formatted(text.length(), video.uuid));
        // A Settings change during the call leaves it unknown which model wrote the text.
        if (model != null && model.equals(client.modelKey())) storeInterpretation(video, text, model);
        return interpretationPart(text);
    }

    private static List<Map<String, Object>> interpretationPart(String text) {
        var part = new LinkedHashMap<String, Object>();
        part.put("type", "text");
        part.put("text", DEDICATED_INTERPRETATION_PREFIX + text);
        return List.of(part);
    }

    private static @Nullable String storedInterpretation(Long attId, @Nullable String model) {
        if (model == null) return null;
        return Tx.run(() -> {
            var att = (MessageAttachment) MessageAttachment.findById(attId);
            return att != null && model.equals(att.videoInterpretationModel) && att.videoInterpretation != null
                    && !att.videoInterpretation.isBlank() ? att.videoInterpretation : null;
        });
    }

    /** Best-effort: a description that cannot be stored is still sent, and asked for again next turn. */
    private static void storeInterpretation(MessageAttachment video, String text, String model) {
        try {
            Tx.run(() -> {
                var att = (MessageAttachment) MessageAttachment.findById(video.id);
                if (att == null) return;
                att.videoInterpretation = text;
                att.videoInterpretationModel = model;
                att.save();
            });
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY, "dedicated video description of attachment %s was not stored: %s"
                    .formatted(video.uuid, e.getMessage()));
        }
    }

    /**
     * The strategy the agent's chat model would use — {@code supportsVideo} ⇒ NATIVE_VIDEO (the whole
     * clip as a {@code video_url}), else {@code supportsVision} ⇒ MULTI_IMAGE, else TEXT_SUMMARY.
     * Only tests call it: the Settings panel's "which strategy would my model use" line (JCLAW-223)
     * is the frontend's own copy of this rule, and {@link #dispatch} reads the request's model. Does
     * not model the inline size cap (an over-cap clip degrades to MULTI_IMAGE, or TEXT_SUMMARY
     * without vision).
     */
    public static Strategy strategyFor(Agent agent) {
        if (AgentService.supportsVideo(agent)) return Strategy.NATIVE_VIDEO;
        if (AgentService.supportsVision(agent)) return Strategy.MULTI_IMAGE;
        return Strategy.TEXT_SUMMARY;
    }

    private static List<Map<String, Object>> nativeVideo(MessageAttachment video) {
        EventLogger.info(EVENT_CATEGORY, "native-video: video_url whole clip (%d bytes), attachment=%s"
                .formatted(video.sizeBytes, video.uuid));
        return List.of(VideoUrlAdapter.contentPart(video));
    }

    private static List<Map<String, Object>> multiImageOrTextSummary(MessageAttachment video, @Nullable Agent agent) {
        try {
            var sampled = FrameSampler.sample(video);
            EventLogger.info(EVENT_CATEGORY, "multi-image: %d frames, attachment=%s"
                    .formatted(sampled.frames().size(), video.uuid));
            return MultiImageVideoAdapter.contentParts(sampled.frames(), sampled.durationSeconds());
        } catch (FrameSamplingException e) {
            EventLogger.warn(EVENT_CATEGORY, "multi-image frame extraction failed (%s); falling back to text summary for attachment %s"
                    .formatted(e.getMessage(), video.uuid));
            return textSummary(video, agent);
        }
    }

    private static List<Map<String, Object>> textSummary(MessageAttachment video, @Nullable Agent agent) {
        EventLogger.info(EVENT_CATEGORY, "text-summary: attachment=" + video.uuid);
        return TextSummaryVideoAdapter.contentParts(video, agent);
    }
}
