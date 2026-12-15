package agents;

import llm.LlmTypes.ModelInfo;
import llm.routing.ModelRouter;
import models.Agent;
import org.jspecify.annotations.Nullable;
import services.caption.CaptionRouter;
import services.transcription.TranscriptionRouter;
import services.video.VideoInterpretationRouter;

/**
 * What an agent can take of each kind of media (JF-1157): its {@link MediaSwitches}, and whether its own model, with
 * them applied, views pictures. A fallback step reads it to tell a file the agent cannot take at all, whose note says
 * so plainly that the agent tells the sender rather than asking for the file again, from one that failed this time.
 *
 * @param picturesNative whether the agent's own model views pictures with its vision switch applied
 * @param audioNative    whether the agent's own model hears audio with its audio switch applied
 */
public record MediaAccess(MediaSwitches switches, boolean picturesNative, boolean audioNative) {

    public enum Kind { PICTURE, AUDIO, VIDEO }

    /** Every switch on, on a model that takes everything: a turn with no agent. */
    public static final MediaAccess ALL = new MediaAccess(MediaSwitches.ALL_ON, true, true);

    public static MediaAccess of(@Nullable Agent agent) {
        if (agent == null) return ALL;
        var switches = MediaSwitches.of(agent);
        var model = ownModel(agent, switches);
        return new MediaAccess(switches, model != null && model.supportsVision(), model != null && model.supportsAudio());
    }

    /**
     * Whether {@code agent} can take {@code kind} at all: its own model takes it as such with its switch on, or its
     * fallback switch is on and the model that fallback needs is set in Settings. Neither a conversation's model pick
     * nor whether one file's fallback will succeed is counted; a router agent's model takes what any model it routes
     * to takes.
     */
    public static boolean canTake(Agent agent, Kind kind) {
        var model = ownModel(agent, MediaSwitches.of(agent));
        return switch (kind) {
            case PICTURE -> of(agent).picturesAtAll();
            case AUDIO -> of(agent).audioAtAll();
            // Frames go to a model with vision, or are summarized from the caption model's descriptions of them.
            case VIDEO -> model != null && (model.supportsVideo() || model.supportsVision())
                    || VideoInterpretationRouter.configuredService().isPresent()
                    || CaptionRouter.configuredService().isPresent();
        };
    }

    /** Whether a picture the model is not sent reaches it as a description: captions on, with a caption model set. */
    public boolean picturesDescribed() {
        return switches.captions() && CaptionRouter.configuredService().isPresent();
    }

    /** Whether the agent can take a picture at all, as such or as its description. */
    public boolean picturesAtAll() {
        return picturesNative || picturesDescribed();
    }

    /** Whether audio the model is not sent reaches it as a transcript: transcription on, with an engine set. */
    public boolean audioTranscribed() {
        return switches.transcription() && TranscriptionRouter.configuredService().isPresent();
    }

    /** Whether the agent can take audio at all, as such or as its transcript. */
    public boolean audioAtAll() {
        return audioNative || audioTranscribed();
    }

    private static @Nullable ModelInfo ownModel(Agent agent, MediaSwitches switches) {
        return switches.applyTo(ModelRouter.findModel(agent.modelProvider, agent.modelId).orElse(null));
    }
}
