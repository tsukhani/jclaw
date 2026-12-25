package agents;

import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.EventLogger;

import java.util.List;

/**
 * A streamed turn's media downgrades, by the sync loop's rules ({@code ToolCallLoopRunner.handleLlmCallException}): a
 * call refused for its audio format is sent again with the transcripts, and one refused for its image format with the
 * captions, once each per turn, in whichever round the refusal comes. Only media sent natively, to the turn's model or
 * to its fallback, is downgraded, as a model without audio or vision support is sent the text from the start, and a call
 * that streamed anything is never sent again. The images the turn's tools returned ({@link ToolImages}) go to captions
 * with the uploaded ones. One instance serves a whole turn, on the turn's thread, or a routed turn until its promotion
 * ({@link #forNextModel}). The sync loop keeps its state here too and rewrites the messages itself, and a side
 * question's call ({@link SideQuestion}) uses {@link #downgrade} alone.
 */
public final class StreamedMediaRetry {

    /** Outcome label for a passthrough log when the call failed, or a refused medium had nothing to stand in for it. */
    private static final String OUTCOME_ERROR = "error";

    /** One streamed call on {@code messages}; null when the turn was canceled while waiting, its callbacks told. */
    @FunctionalInterface
    interface Call {
        LlmProvider.@Nullable StreamAccumulator send(List<ChatMessage> messages) throws InterruptedException;
    }

    /** A round's settled call, and the messages it sent, which the turn's later rounds build on. */
    record Sent(LlmProvider.StreamAccumulator accumulator, List<ChatMessage> messages) {}

    private final List<VisionAudioAssembler.AudioBearer> audioBearers;
    private final List<VisionAudioAssembler.ImageBearer> imageBearers;
    private final boolean audioNative;
    private final boolean imagesNative;
    private final MediaAccess access;
    private final ToolImages toolImages;
    private volatile boolean audioToFallback;
    private volatile boolean imagesToFallback;
    private boolean audioDowngraded;
    private boolean imagesDowngraded;
    private boolean transcriptMissing;

    StreamedMediaRetry(List<VisionAudioAssembler.AudioBearer> audioBearers,
                       List<VisionAudioAssembler.ImageBearer> imageBearers, boolean audioNative, boolean imagesNative,
                       MediaAccess access) {
        this(audioBearers, imageBearers, audioNative, imagesNative, access, new ToolImages(access));
    }

    private StreamedMediaRetry(List<VisionAudioAssembler.AudioBearer> audioBearers,
                               List<VisionAudioAssembler.ImageBearer> imageBearers, boolean audioNative,
                               boolean imagesNative, MediaAccess access, ToolImages toolImages) {
        this.audioBearers = List.copyOf(audioBearers);
        this.imageBearers = List.copyOf(imageBearers);
        this.audioNative = audioNative;
        this.imagesNative = imagesNative;
        this.access = access;
        this.toolImages = toolImages;
    }

    MediaAccess access() {
        return access;
    }

    List<VisionAudioAssembler.AudioBearer> audioBearers() {
        return audioBearers;
    }

    List<VisionAudioAssembler.ImageBearer> imageBearers() {
        return imageBearers;
    }

    boolean audioNative() {
        return audioNative;
    }

    boolean imagesNative() {
        return imagesNative;
    }

    boolean audioDowngraded() {
        return audioDowngraded;
    }

    boolean imagesDowngraded() {
        return imagesDowngraded;
    }

    /** True when the turn sends its voice notes as transcripts: the model lacks audio, or refused their format. */
    boolean sendsTranscripts() {
        return audioDowngraded || !audioNative;
    }

    /** True when the turn sends its pictures as captions: the model lacks vision, or refused their format. */
    boolean sendsCaptions() {
        return imagesDowngraded || !imagesNative;
    }

    /** The sync loop's downgrade of the uploaded audio, which rewrites the messages itself. */
    void audioRefused() {
        audioDowngraded = true;
    }

    /** The sync loop's downgrade of the uploaded pictures, which rewrites the messages itself. */
    void imagesRefused() {
        imagesDowngraded = true;
    }

    /** What the turn sends as text to its fallback too, whichever of the two refused it. */
    RequestSource.Refused refused() {
        return new RequestSource.Refused(audioDowngraded, imagesDowngraded);
    }

    /**
     * The fallback, {@code model}, is sent the uploads it takes as such, whether or not the turn's own model takes them:
     * its refusal of one then downgrades it as the model's own does.
     */
    void fallbackTakes(@Nullable ModelInfo model) {
        audioToFallback = model != null && model.supportsAudio();
        imagesToFallback = model != null && model.supportsVision();
    }

    /** Whether the fallback alone was sent the voice notes as audio, the turn's own model having what stands in for them. */
    boolean onlyFallbackHeard() {
        return audioToFallback && !audioNative;
    }

    /** A turn with no uploaded media to downgrade. */
    static StreamedMediaRetry none(MediaAccess access) {
        return new StreamedMediaRetry(List.of(), List.of(), false, false, access);
    }

    /** The uploads of {@code opened}, a routed turn's messages built for its next model, which has refused none of them. */
    static StreamedMediaRetry forNextModel(RequestSource.Opening opened, MediaAccess access, ToolImages toolImages) {
        var model = opened.model();
        return new StreamedMediaRetry(opened.hydration().audioBearers(), opened.hydration().imageBearers(),
                model != null && model.supportsAudio(), model != null && model.supportsVision(), access, toolImages);
    }

    ToolImages toolImages() {
        return toolImages;
    }

    /**
     * {@code first}, the call a round sent on {@code messages}, sent again through {@code resend} for each downgrade its
     * refusal allows; null when the turn was canceled while waiting. The first round logs every medium's passthrough
     * outcome, and a later round those it downgraded.
     */
    @Nullable Sent settle(Agent agent, Conversation conversation, LlmProvider provider, boolean firstRound,
                          List<ChatMessage> messages, LlmProvider.StreamAccumulator first, Call resend)
            throws InterruptedException {
        boolean audioBefore = audioDowngraded;
        boolean imagesBefore = imagesDowngraded;
        var acc = first;
        var sent = messages;
        for (var refusal = acc.error(); refusal != null && !acc.deltaSent(); refusal = acc.error()) {
            var rewritten = downgrade(agent, conversation, provider, sent, refusal);
            if (rewritten == null) break;
            // After the rewrite, as the sync loop's resent round begins: a kill while it waited for a transcript
            // (at most a minute per voice note) or a caption sends nothing more.
            AgentRunner.checkSubagentCancel(conversation);
            var retry = resend.send(rewritten);
            if (retry == null) return null;
            acc = retry;
            sent = rewritten;
        }
        var error = acc.error();
        var errorTag = error == null ? null : AudioRetryStrategy.shortErrorTag(error);
        boolean audioNow = audioDowngraded != audioBefore;
        if (!audioBearers.isEmpty() && !transcriptMissing && (firstRound || audioNow)) {
            AudioRetryStrategy.logAudioPassthroughOutcome(agent, conversation, provider,
                    AudioRetryStrategy.passthroughOutcome(error != null, audioNow, audioNative), errorTag,
                    audioNative && !audioDowngraded, audioNow || !audioNative);
        }
        boolean imagesNow = imagesDowngraded != imagesBefore;
        if (!imageBearers.isEmpty() && (firstRound || imagesNow)) {
            ImageRetryStrategy.logImagePassthroughOutcome(agent, conversation, provider,
                    ImageRetryStrategy.passthroughOutcome(error != null, imagesNow, imagesNative), errorTag,
                    imagesNative && !imagesDowngraded);
        }
        return new Sent(acc, sent);
    }

    /**
     * {@code sent} with the medium {@code refusal} names downgraded; null when the refusal allows no downgrade, so it
     * stands. {@code sent} is the list the bearers address.
     */
    @Nullable List<ChatMessage> downgrade(Agent agent, Conversation conversation, LlmProvider provider,
                                          List<ChatMessage> sent, Exception refusal) {
        if (!audioDowngraded && (audioNative || audioToFallback) && !audioBearers.isEmpty()
                && AudioRetryStrategy.isAudioFormatRejection(refusal)) {
            audioDowngraded = true;
            // Rewritten before the check: the rewrite waits for the Whisper job the upload started, which a quick
            // refusal usually comes back ahead of (JCLAW-165).
            var rewritten = VisionAudioAssembler.applyTranscriptsForCapability(sent, audioBearers, false, access);
            // With transcription off the agent's audio goes as a note, which nothing is missing for.
            if (!onlyFallbackHeard() && access.switches().transcription()
                    && !AudioRetryStrategy.anyTranscriptAvailable(audioBearers)) {
                transcriptMissing = true;
                AudioRetryStrategy.logAudioPassthroughOutcome(agent, conversation, provider, OUTCOME_ERROR,
                        "no_transcript_after_rejection", true, true);
                return null;
            }
            EventLogger.warn("llm", agent.name, conversation.channelType,
                    "Provider %s rejected the audio format; retrying with a Whisper transcript"
                            .formatted(provider.config().name()));
            // The transcript rebuild puts each image part back, so an image the model was sent as a caption, or whose
            // format it refused, goes back to its caption.
            return imagesDowngraded || !imagesNative
                    ? VisionAudioAssembler.applyCaptionsForCapability(rewritten, imageBearers, false, false, access)
                    : rewritten;
        }
        var uploads = !imagesDowngraded && (imagesNative || imagesToFallback) && !imageBearers.isEmpty();
        var tools = !toolImages.downgraded() && toolImages.pixelsSent();
        if ((uploads || tools) && ImageRetryStrategy.isImageFormatRejection(refusal)) {
            // Either kind may be the one refused, and the turn resends its images once.
            toolImages.downgrade();
            EventLogger.warn("llm", agent.name, conversation.channelType,
                    "Provider %s rejected the image format; retrying with captions".formatted(provider.config().name()));
            if (!uploads) return sent;
            imagesDowngraded = true;
            return VisionAudioAssembler.applyCaptionsForCapability(sent, imageBearers, false,
                    audioNative && !audioDowngraded, access);
        }
        return null;
    }
}
