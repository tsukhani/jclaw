package agents;

import llm.LlmTypes.ModelInfo;
import llm.routing.ModelRouter;
import models.Agent;
import org.jspecify.annotations.Nullable;
import services.caption.CaptionRouter;
import services.transcription.TranscriptionRouter;
import services.video.VideoInterpretationRouter;

import java.util.Set;

/**
 * What an agent can take of each kind of media (JF-1157): its {@link MediaSwitches}, and whether its own model, with
 * them applied, views pictures. A fallback step reads it to tell a file the agent cannot take at all, whose note says
 * so plainly that the agent tells the sender rather than asking for the file again, from one that failed this time.
 *
 * @param picturesNative whether the agent's own model views pictures with its vision switch applied
 * @param audioNative    whether the agent's own model hears audio with its audio switch applied
 * @param videoNative    whether the agent's own model watches video with its video switch applied
 * @param filesOpenable  whether the agent can open a file attached to a message, which reaches it as a workspace path
 *                       (JF-1162): its model calls tools and one of {@link #FILE_TOOLS} is enabled for it
 */
public record MediaAccess(MediaSwitches switches, boolean picturesNative, boolean audioNative, boolean videoNative,
                          boolean filesOpenable) {

    public enum Kind { PICTURE, AUDIO, VIDEO, FILE }

    /** The tools that can open an attached file. */
    public static final Set<String> FILE_TOOLS = Set.of("filesystem", "documents", ToolRegistry.EXEC_TOOL);

    /** Every switch on, on a model that takes everything: a turn with no agent. */
    public static final MediaAccess ALL = new MediaAccess(MediaSwitches.ALL_ON, true, true, true, true);

    public MediaAccess(MediaSwitches switches, boolean picturesNative, boolean audioNative, boolean videoNative) {
        this(switches, picturesNative, audioNative, videoNative, true);
    }

    /**
     * Reads the agent's tool settings only from {@link ToolRegistry#cachedDisabledTools}, as most callers hold no
     * transaction; with none cached, files count as openable, the answer before JF-1162. {@link #withTools} reads them.
     */
    public static MediaAccess of(@Nullable Agent agent) {
        return agent == null ? ALL : of(agent, ToolRegistry.cachedDisabledTools(agent));
    }

    /** {@link #of}, reading the agent's tool settings from the database if need be: inside a transaction only. */
    public static MediaAccess withTools(Agent agent) {
        return of(agent, ToolRegistry.loadDisabledTools(agent));
    }

    private static MediaAccess of(Agent agent, @Nullable Set<String> disabledTools) {
        var switches = MediaSwitches.of(agent);
        var model = ownModel(agent, switches);
        return new MediaAccess(switches, model != null && model.supportsVision(), model != null && model.supportsAudio(),
                model != null && model.supportsVideo(), disabledTools == null || opensFiles(model, disabledTools));
    }

    public MediaAccess withFilesOpenable(boolean openable) {
        return new MediaAccess(switches, picturesNative, audioNative, videoNative, openable);
    }

    /** A model of unknown tool support is taken to call them, as {@link ModelInfo#toolCallingSupported} does. */
    private static boolean opensFiles(@Nullable ModelInfo model, Set<String> disabled) {
        return (model == null || model.toolCallingSupported()) && !disabled.containsAll(FILE_TOOLS);
    }

    /**
     * Whether {@code agent} can take {@code kind} at all: its own model takes it as such with its switch on, or its
     * fallback switch is on and the model that fallback needs is set in Settings. Neither a conversation's model pick
     * nor whether one file's fallback will succeed is counted; a router agent's model takes what any model it routes
     * to takes. {@link Kind#FILE} reads the agent's tool settings, so it is asked inside a transaction.
     */
    public static boolean canTake(Agent agent, Kind kind) {
        return (kind == Kind.FILE ? withTools(agent) : of(agent)).canTake(kind);
    }

    /** Whether this agent can take {@code kind} at all, as {@link #canTake(Agent, Kind)} says. */
    public boolean canTake(Kind kind) {
        return switch (kind) {
            case PICTURE -> picturesAtAll();
            case AUDIO -> audioAtAll();
            case VIDEO -> videoAtAll();
            case FILE -> filesOpenable;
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

    /**
     * Whether a video the model is not sent as such reaches it another way: interpretation on, with a video model set,
     * a model that views its frames, or a caption model to summarize them. The captions switch covers pictures only.
     */
    public boolean videoInterpreted() {
        return switches.videoInterpretation() && (picturesNative
                || VideoInterpretationRouter.configuredService().isPresent()
                || CaptionRouter.configuredService().isPresent());
    }

    /** Whether the agent can take a video at all, as such or interpreted. */
    public boolean videoAtAll() {
        return videoNative || videoInterpreted();
    }

    private static @Nullable ModelInfo ownModel(Agent agent, MediaSwitches switches) {
        return switches.applyTo(ModelRouter.findModel(agent.modelProvider, agent.modelId).orElse(null));
    }
}
