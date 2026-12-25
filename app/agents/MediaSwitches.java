package agents;

import llm.LlmTypes.ModelInfo;
import models.Agent;
import org.jspecify.annotations.Nullable;

/**
 * An agent's media switches (JF-1157): each media switch narrows what the agent's model is sent as such, and each
 * fallback switch decides whether what it is not sent reaches it as a stand-in made by another model or as a note.
 * {@link ModelResolver} applies the media switches to every model it hands a reader, and each fallback step reads its
 * own switch here, so no reader decides either for itself.
 *
 * @param vision        off, the agent's model is sent its pictures as a model without vision is
 * @param captions      off, a picture the model does not view reaches it as a note and never goes to the caption model
 * @param audio         off, the agent's model is sent its audio as a model without audio is (JF-1159)
 * @param transcription off, audio the model does not hear reaches it as a note and never goes to the transcription
 *                      engine
 * @param video         off, the agent's model is sent its videos as a model without video is (JF-1160)
 * @param videoInterpretation off, a video the model does not take as such reaches it as a note, and neither it nor its
 *                      frames go to the video model or the caption model
 */
public record MediaSwitches(boolean vision, boolean captions, boolean audio, boolean transcription, boolean video,
                            boolean videoInterpretation) {

    /** Every switch on: what a turn with no agent, or an agent as it starts, gets. */
    public static final MediaSwitches ALL_ON = new MediaSwitches(true, true, true, true, true, true);

    public static MediaSwitches of(@Nullable Agent agent) {
        return agent == null ? ALL_ON : new MediaSwitches(agent.visionEnabled, agent.captionsEnabled,
                agent.audioEnabled, agent.transcriptionEnabled, agent.videoEnabled, agent.videoInterpretationEnabled);
    }

    /** Gives {@code agent}, which the caller saves, these switches. */
    public void setOn(Agent agent) {
        agent.visionEnabled = vision;
        agent.captionsEnabled = captions;
        agent.audioEnabled = audio;
        agent.transcriptionEnabled = transcription;
        agent.videoEnabled = video;
        agent.videoInterpretationEnabled = videoInterpretation;
    }

    /** {@code model} as the agent's model is sent media: without each input whose switch is off. */
    public @Nullable ModelInfo applyTo(@Nullable ModelInfo model) {
        return model == null ? null : model.withMedia(vision, audio, video);
    }
}
