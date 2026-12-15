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
 * captions, once each per turn, in whichever round the refusal comes. Only media the model was sent natively is
 * downgraded, as the prologue already sent a model without audio or vision support the text, and a call that streamed
 * anything is never sent again. The images the turn's tools returned ({@link ToolImages}) go to captions with the
 * uploaded ones. One instance serves a whole turn, on the turn's thread, or a routed turn until its promotion
 * ({@link #promotedTo}); a side question's call ({@link SideQuestion}) uses {@link #downgrade} alone.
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
    private boolean audioDowngraded;
    private boolean imagesDowngraded;
    private boolean transcriptMissing;

    StreamedMediaRetry(List<VisionAudioAssembler.AudioBearer> audioBearers,
                       List<VisionAudioAssembler.ImageBearer> imageBearers, boolean audioNative, boolean imagesNative,
                       MediaAccess access) {
        this.audioBearers = List.copyOf(audioBearers);
        this.imageBearers = List.copyOf(imageBearers);
        this.audioNative = audioNative;
        this.imagesNative = imagesNative;
        this.access = access;
        this.toolImages = new ToolImages(access);
    }

    MediaAccess access() {
        return access;
    }

    /** A turn with no uploaded media to downgrade. */
    static StreamedMediaRetry none(MediaAccess access) {
        return new StreamedMediaRetry(List.of(), List.of(), false, false, access);
    }

    /**
     * This turn's uploads as a routed turn's promoted call sends them to {@code model}, which the request was rebuilt for
     * ({@link VisionAudioAssembler#forModel}): natively only what this call sent natively and {@code model} takes, so a
     * downgrade never puts back a medium the promoted model does not take.
     */
    StreamedMediaRetry promotedTo(@Nullable ModelInfo model) {
        return new StreamedMediaRetry(audioBearers, imageBearers,
                audioNative && !audioDowngraded && model != null && model.supportsAudio(),
                imagesNative && !imagesDowngraded && model != null && model.supportsVision(), access);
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
            AudioRetryStrategy.logAudioPassthroughOutcome(agent, conversation, provider, outcome(error, audioNow),
                    errorTag, audioNow || !audioNative);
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
        if (!audioDowngraded && audioNative && !audioBearers.isEmpty()
                && AudioRetryStrategy.isAudioFormatRejection(refusal)) {
            audioDowngraded = true;
            // Rewritten before the check: the rewrite waits for the Whisper job the upload started, which a quick
            // refusal usually comes back ahead of (JCLAW-165).
            var rewritten = VisionAudioAssembler.applyTranscriptsForCapability(sent, audioBearers, false, access);
            // With transcription off the agent's audio goes as a note, which nothing is missing for.
            if (access.switches().transcription() && !AudioRetryStrategy.anyTranscriptAvailable(audioBearers)) {
                transcriptMissing = true;
                AudioRetryStrategy.logAudioPassthroughOutcome(agent, conversation, provider, OUTCOME_ERROR,
                        "no_transcript_after_rejection", true);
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
        var uploads = !imagesDowngraded && imagesNative && !imageBearers.isEmpty();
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

    private static String outcome(@Nullable Exception error, boolean downgraded) {
        if (error != null) return OUTCOME_ERROR;
        return downgraded ? "downgraded" : "accepted";
    }
}
