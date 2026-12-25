package agents;

import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ToolDef;
import llm.routing.RoutedTurn;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * What a turn's first request was built from, so a model that takes a call over is sent the request a turn on it would
 * send, uploads included, rather than the one fitted to the model that failed: that one holds a video's summary where
 * the clip was, and only the history the other model's window kept (JF-946). Taken once the turn has stored and
 * compacted what it will, and read only, since a failover builds from it on a thread of its own.
 *
 * @param history  the system prompt and the stored messages, neither pruned, trimmed nor fitted to a model
 * @param recalled the text {@code trailing} carries that the trim leaves room for: the memories and withheld skills
 * @param trailing what the turn put after its history: the clock, with what it recalled. Kept rather than built again,
 *                 so every model of the turn is told the same time and the same memories
 */
record RequestSource(Agent agent, Conversation conversation, @Nullable List<ToolDef> tools, MediaAccess access,
                     MessageHydrator.Hydration history, String recalled, List<ChatMessage> trailing) {

    /**
     * The messages a turn starts from on one model, and that model as they were fitted to it.
     *
     * @param hydration the history and what follows it, with the uploads' places in it
     * @param model     as its provider lists it, less the media the turn has seen refused; null when it lists none
     */
    record Opening(MessageHydrator.Hydration hydration, @Nullable ModelInfo model) {}

    /** Media a model refused in this turn, which go as text from then on. */
    record Refused(boolean audio, boolean images) {
        static final Refused NONE = new Refused(false, false);
    }

    /** Whether a call of the turn can be handed to another model, which is all a turn keeps its source for. */
    static boolean wanted(Agent agent, Conversation conversation) {
        return agent.fallbackProvider != null || RoutedTurn.current(conversation) != null;
    }

    /**
     * The turn's opening for the model {@code conversation} resolves to on {@code provider}, trimmed to leave room for
     * {@code tail}, what the turn has added since, with {@code images} woven in, and for {@code note}. Waits on a
     * transcript or a caption the model needs, so no transaction may be open.
     */
    Opening openingFor(LlmProvider provider, Refused refused, List<ChatMessage> tail, @Nullable String note,
                       ContextWindowManager.Additions images) {
        var listed = ModelResolver.resolveModelInfo(agent, conversation, provider).orElse(null);
        var model = listed == null ? null : listed.withMedia(!refused.images(), !refused.audio(), true);
        int reserved = ContextWindowManager.reservedTokens(note == null ? recalled : recalled + note, agent, conversation,
                provider);
        var shortened = history.messages();
        if (tail.isEmpty()) {
            shortened = AgentPromptPreparer.prunedAndCompressed(shortened, agent, conversation, tools);
        } else {
            int opening = shortened.size() + trailing.size();
            var whole = new ArrayList<>(shortened);
            whole.addAll(trailing);
            whole.addAll(tail);
            // Shortened as the loop's next call shortens it, which changes no message's place.
            var viewed = AgentPromptPreparer.prunedAndCompressed(whole, agent, conversation, tools);
            var woven = images.to(viewed);
            reserved += ContextWindowManager.reservedTokens(woven.subList(opening, woven.size()), agent, conversation,
                    provider);
            shortened = viewed.subList(0, history.messages().size());
        }
        var fitted = AgentPromptPreparer.fitted(history.afterDroppingOldest(shortened, 0), agent, conversation, provider,
                model, tools, access, reserved, null);
        var messages = new ArrayList<>(fitted.messages());
        messages.addAll(trailing);
        return new Opening(fitted.afterDroppingOldest(messages, 0), model);
    }
}
