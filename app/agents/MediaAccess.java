package agents;

import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ToolDef;
import llm.routing.ModelRouter;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.caption.CaptionRouter;
import services.transcription.TranscriptionRouter;
import services.video.VideoInterpretationRouter;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What an agent can take of each kind of media (JF-1157): its {@link MediaSwitches}, and whether its own model, with
 * them applied, views pictures. A fallback step reads it to tell a file the agent cannot take at all, whose note says
 * so plainly that the agent tells the sender rather than asking for the file again, from one that failed this time.
 *
 * @param picturesNative whether the agent's own model views pictures with its vision switch applied
 * @param audioNative    whether the agent's own model hears audio with its audio switch applied
 * @param videoNative    whether the agent's own model watches video with its video switch applied
 * @param filesOpenable  whether the turn can open a file attached to a message, which reaches it as a workspace path
 *                       (JF-1162): its model calls tools and the turn offers one of {@link #FILE_TOOLS} (JF-1167)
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
     * With files counted as openable, since that depends on the turn's tools: a caller that builds a message's file
     * notes takes {@link #forTurn} instead.
     */
    public static MediaAccess of(@Nullable Agent agent) {
        if (agent == null) return ALL;
        var switches = MediaSwitches.of(agent);
        var model = ownModel(agent, switches);
        return new MediaAccess(switches, model != null && model.supportsVision(), model != null && model.supportsAudio(),
                model != null && model.supportsVideo(), true);
    }

    /**
     * For a turn that offers its model {@code tools}, null for none: every build of the turn's messages takes this one
     * value, so the file notes the model reads and the tools it is offered cannot disagree.
     */
    public static MediaAccess forTurn(Agent agent, @Nullable List<ToolDef> tools) {
        var access = of(agent);
        var model = ownModel(agent, access.switches());
        var offered = tools == null ? Set.<String>of()
                : tools.stream().map(t -> t.function().name()).collect(Collectors.toSet());
        return access.withFilesOpenable((model == null || model.toolCallingSupported())
                && FILE_TOOLS.stream().anyMatch(offered::contains));
    }

    /** {@link #forTurn} for the next turn on {@code conversation}, offered its tools as that turn is: inside a transaction. */
    public static MediaAccess forConversation(Agent agent, Conversation conversation) {
        return forTurn(agent, AgentPromptPreparer.turnTools(agent, conversation,
                DangerousActionGate.ownerReadsAlone(conversation.id, conversation.channelType, conversation.peerId)));
    }

    public MediaAccess withFilesOpenable(boolean openable) {
        return new MediaAccess(switches, picturesNative, audioNative, videoNative, openable);
    }

    /**
     * Whether {@code agent} can take {@code kind} at all: its own model takes it as such with its switch on, or its
     * fallback switch is on and the model that fallback needs is set in Settings. Neither a conversation's model pick
     * nor whether one file's fallback will succeed is counted; a router agent's model takes what any model it routes
     * to takes. Not for {@link Kind#FILE}, which depends on the turn's tools ({@link #forTurn}).
     */
    public static boolean canTake(Agent agent, Kind kind) {
        if (kind == Kind.FILE) throw new IllegalArgumentException("whether a file opens depends on the turn's tools");
        return of(agent).canTake(kind);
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
