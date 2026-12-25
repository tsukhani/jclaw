package agents;

import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ToolDef;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.ConversationService;
import services.EventLogger;
import services.SessionCompactor;
import services.TaskToolPolicy;
import services.Tx;
import tools.CcrRetrieveTool;
import tools.CheckListTool;
import tools.ConversationSearchTool;
import utils.LatencyTrace;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * JCLAW-678: prologue preparation and media-capability orchestration for both
 * the synchronous and streaming agent paths. Runs the short JPA transaction that
 * assembles the system prompt, hydrates history into messages, resolves the
 * provider, and loads tool defs — then, outside any transaction, applies the
 * compression → compaction → context-window trim → audio/vision/video capability
 * rewrites before the LLM call.
 *
 * <p>Extracted from {@link AgentRunner}. The sync ({@link #prepareSyncData} +
 * {@link #rewriteSyncMedia}) and streaming ({@link #buildStreamingPrologue} +
 * {@link #applyMediaRewrite}) shapes are deliberately kept as separate methods:
 * the two paths pass different argument values (the sync path assembles with
 * {@link #turnDisabled}'s set, null unless a fence or a guest applies, and
 * threads a once-resolved {@code modelInfo}; the streaming path loads
 * {@code disabledTools} and takes the model its caller resolved). Preserving each
 * path's exact arguments is the responsibility-preserving contract — see the
 * JCLAW-678 blueprint risk note.
 *
 * <p>Tx-boundary invariant: {@link #prepareSyncData} / {@link #buildStreamingPrologue}
 * return fully-materialized, Tx-committed data. No lazily-loaded entity or open
 * transaction escapes the return, preserving the "no JDBC connection held during
 * the LLM/tool HTTP calls" design.
 */
final class AgentPromptPreparer {

    private AgentPromptPreparer() {}

    /**
     * Read-only prologue data computed for the synchronous path in the prologue's
     * JPA transaction. Threads the resolved provider pair and the media bearers
     * through to the capability-rewrite step and the tool loop, and the turn's
     * recalled memories and withheld skills through to the trailing message.
     */
    record PreparedData(
        List<ChatMessage> messages,
        String recalledMemories,
        String withheldSkills,
        LlmProvider primary,
        LlmProvider.@Nullable Fallback fallback,
        List<ToolDef> tools,
        List<VisionAudioAssembler.AudioBearer> audioBearers,
        List<VisionAudioAssembler.ImageBearer> imageBearers,
        List<VisionAudioAssembler.VideoBearer> videoBearers,
        @Nullable RequestSource source
    ) {}

    /**
     * Bundle of read-only prologue data computed in the prologue's JPA transaction,
     * with the memories {@link SystemPromptAssembler#recallForTurn} read just before
     * it. Used by the streaming path to fold what used to be 5+ separate
     * {@code Tx.run} blocks into one round-trip to the connection pool, after the
     * memories' own.
     */
    record PreparedPrologue(
        SystemPromptAssembler.AssembledPrompt assembled,
        String withheldSkills,
        List<ChatMessage> messages,
        List<ToolDef> tools,
        Set<String> disabledTools,
        List<VisionAudioAssembler.AudioBearer> audioBearers,
        List<VisionAudioAssembler.ImageBearer> imageBearers,
        List<VisionAudioAssembler.VideoBearer> videoBearers,
        @Nullable RequestSource source
    ) {}

    /**
     * Synchronous prologue Tx: persist the user message, re-fetch the managed
     * conversation, assemble the system prompt + compaction summary + parent-context,
     * hydrate messages and tool definitions, and resolve the provider. The turn's
     * memories are read before it, in a transaction of their own
     * ({@link SystemPromptAssembler#recallForTurn}). Returns {@link Optional#empty()}
     * (after persisting the canned error via the sink) when no provider is configured.
     */
    static Optional<PreparedData> prepareSyncData(Agent agent, String userMessage,
                                        @Nullable List<AttachmentService.Input> attachments,
                                        Long conversationId, AgentExecutionSink sink, LatencyTrace trace) {
        // JCLAW-960: BEFORE any Tx, so recall's embedding round-trip holds no pooled connection.
        var queryEmbedding = QueryEmbedPrefetch.embed(userMessage);
        // JF-1090: before the Tx that saves the user's message, so a recall error
        // cannot roll that message back.
        var memories = SystemPromptAssembler.recallForTurn(agent, userMessage, queryEmbedding, conversationId);
        return Tx.run(() -> {
            // Re-read inside the transaction; the caller resolved this id moments ago, so a
            // miss means the row vanished mid-turn rather than a bad id.
            var conv = Objects.requireNonNull(ConversationService.findById(conversationId),
                    "conversation disappeared mid-turn");
            sink.appendUserMessage(userMessage, attachments);
            trace.mark(LatencyTrace.PROLOGUE_CONV_RESOLVED);
            trace.agentId(AgentRunner.agentIdOf(agent));

            var ownerReadsAlone = DangerousActionGate.ownerReadsAlone(conv);
            var assembled = SystemPromptAssembler.assemble(agent, userMessage, turnDisabled(agent, conv, ownerReadsAlone),
                    conv.channelType, queryEmbedding, conv, memories);
            var tools = turnTools(agent, conv, ownerReadsAlone);
            var hydration = MessageHydrator.buildMessages(turnSystemPrompt(assembled.systemPrompt(), conv), conv,
                    MediaAccess.forTurn(agent, tools));

            // JCLAW-108: resolve the provider from the effective provider name
            // (conversation override when set, agent default otherwise), not
            // from agent.modelProvider directly. Downstream helpers that take
            // (agent, conv, provider) compute their own effective model id.
            var providerName = ModelResolver.effectiveModelProvider(agent, conv);
            var primary = providerName != null ? ProviderRegistry.get(providerName) : null;
            if (primary == null) {
                var error = AgentRunner.missingProviderError(providerName);
                EventLogger.error("llm", agent.name, null, error);
                sink.appendAssistantMessage(error, null);
                return Optional.empty();
            }
            var fallback = TurnModel.agentsFallback(agent, conv);

            EventLogger.info("llm", agent.name, conv.channelType,
                    "Calling %s / %s".formatted(primary.config().name(), ModelResolver.effectiveModelId(agent, conv)));

            return Optional.of(new PreparedData(hydration.messages(), assembled.recalledMemories(),
                    withheldFor(assembled, ownerReadsAlone), primary, fallback, tools,
                    hydration.audioBearers(), hydration.imageBearers(), hydration.videoBearers(), null));
        });
    }

    /**
     * Synchronous capability rewrite (outside any Tx): compress TOOL-role
     * outputs, compact older turns if over budget, trim to the context window,
     * then rewrite audio / image / video attachments for models that lack the
     * matching capability. Returns a new {@link PreparedData} with the rewritten
     * message list; every other field is threaded through unchanged.
     */
    static PreparedData rewriteSyncMedia(PreparedData prepared, Agent agent, Conversation conversation,
                                         Long conversationId) {
        // JCLAW-38: if the just-built context exceeds the compaction
        // budget, summarize older turns (LLM call, outside Tx) and
        // rebuild. trimToContextWindow below stays as a drop-oldest
        // fallback for when compaction is skipped (too few turns) or
        // fails.
        // JCLAW-465: content-aware compression of TOOL-role outputs, before
        // compaction so the budget check sees the smaller payload. No-op
        // unless the agent's compression is on. When compaction fires it
        // rebuilds from originals; trimToContextWindow below stays the net.
        var compressedMessages = prunedAndCompressed(prepared.messages(), agent, conversation, prepared.tools());
        // Recall and the withheld skills join the list after compaction and the trim, so both count them here (JF-152).
        int trailingTokens = ContextWindowManager.reservedTokens(prepared.recalledMemories() + prepared.withheldSkills(),
                agent, conversation, prepared.primary());
        // JCLAW-1232: the bearers travel WITH the list. Compaction rebuilds it and the trim drops
        // its head, so the hydration-time positions the media rewrites below address are only
        // valid if each step hands back the bearers that match the list it produced.
        var hydrated = new MessageHydrator.Hydration(compressedMessages, prepared.audioBearers(),
                prepared.imageBearers(), prepared.videoBearers());
        var compacted = CompactionGate.maybeCompactAndRebuild(agent, conversationId, null, prepared.primary(), hydrated,
                prepared.tools(), trailingTokens);
        var access = MediaAccess.forTurn(agent, prepared.tools());
        var hydration = fitted(compacted, agent, conversation, prepared.primary(),
                ModelResolver.resolveModelInfo(agent, conversation, prepared.primary()).orElse(null), prepared.tools(),
                access, trailingTokens, agent);
        // Clock and recall ride a trailing message rather than the system prompt (see
        // CurrentTimeInjector). Must mirror applyMediaRewrite's placement: last,
        // after compaction/trim/media, since each of those rebuilds the list.
        var finalMessages = CurrentTimeInjector.inject(hydration.messages(), prepared.recalledMemories(),
                prepared.withheldSkills()
                        + Objects.toString(CheckListTool.reminder(conversation, hydration.messages()), ""));
        return new PreparedData(finalMessages, prepared.recalledMemories(), prepared.withheldSkills(),
                prepared.primary(), prepared.fallback(),
                prepared.tools(),
                hydration.audioBearers(), hydration.imageBearers(), hydration.videoBearers(),
                sourceOf(compacted == hydrated ? hydrated.afterDroppingOldest(prepared.messages(), 0) : compacted, agent,
                        conversation, prepared.tools(), access, prepared.recalledMemories() + prepared.withheldSkills(),
                        finalMessages, hydration.messages().size()));
    }

    /**
     * Run the streaming prologue Tx: load disabled tools, fetch the managed conversation, assemble
     * the system prompt + compaction summary + parent-context, hydrate messages and
     * tool definitions. Everything but the turn's memories runs in this one transaction,
     * so nested Tx.run calls inside helpers open no further connection; the memories are
     * read just before it, in a transaction of their own
     * ({@link SystemPromptAssembler#recallForTurn}), so a recall error cannot doom it.
     *
     * <p>{@code channelType} is the inbound surface of <em>this</em> turn, which
     * drives the assembler's channel guidance. It is normally identical to the
     * conversation's stored {@code channelType} — including for voice mode, which
     * since JCLAW-862 creates its own {@code "voice"} conversation per session
     * rather than borrowing the shared {@code "web"} one. The parameter stays
     * explicit because the turn's surface is the assembler's input, not the row's.
     * Falls back to the stored channel when null.
     */
    static PreparedPrologue buildStreamingPrologue(Agent agent, Conversation conversation,
                                                   String channelType, String userMessage) {
        // JCLAW-960 and JF-1090: BEFORE the Tx — see the sibling calls in prepareSyncData.
        var queryEmbedding = QueryEmbedPrefetch.embed(userMessage);
        var memories = SystemPromptAssembler.recallForTurn(agent, userMessage, queryEmbedding, conversation.id);
        return Tx.run(() -> {
            var convo = Objects.requireNonNull(ConversationService.findById(conversation.id),
                    "conversation disappeared mid-turn");
            // A conversation that carries a tool list is described by it, in the prompt as in the request.
            var ownerReadsAlone = DangerousActionGate.ownerReadsAlone(convo);
            var turnDisabled = turnDisabled(agent, convo, ownerReadsAlone);
            var disabledTools = turnDisabled != null ? turnDisabled : ToolRegistry.loadDisabledTools(agent);
            var promptChannel = channelType != null ? channelType : convo.channelType;
            var assembled0 = SystemPromptAssembler.assemble(agent, userMessage, disabledTools, promptChannel,
                    queryEmbedding, convo, memories);
            var toolDefs = turnTools(agent, convo, ownerReadsAlone);
            var hydration = MessageHydrator.buildMessages(turnSystemPrompt(assembled0.systemPrompt(), convo), convo,
                    MediaAccess.forTurn(agent, toolDefs));
            return new PreparedPrologue(assembled0, withheldFor(assembled0, ownerReadsAlone), hydration.messages(),
                    toolDefs, disabledTools,
                    hydration.audioBearers(), hydration.imageBearers(), hydration.videoBearers(), null);
        });
    }

    /**
     * Streaming capability rewrite. Compaction + context-window trim + the uploads fitted to {@code model}, the turn's
     * model as its provider lists it ({@link #withUploadsFor}).
     *
     * <p>Returns the prologue carrying the rewritten list and the bearers re-based onto it, so the
     * round-1 audio-format retry downstream addresses the list it is actually re-sending
     * (JCLAW-1232). Every other field is threaded through unchanged.
     */
    static PreparedPrologue applyMediaRewrite(Agent agent, Conversation conversation, LlmProvider primary,
                                              PreparedPrologue prepared, @Nullable ModelInfo model) {
        // JCLAW-38: if the just-built context exceeds the compaction budget,
        // summarize older turns (LLM call, outside Tx) and rebuild.
        // trimToContextWindow below stays as a drop-oldest fallback for
        // when compaction is skipped or fails.
        // JCLAW-465: same content-aware compression hook on the streaming path.
        var compressedMessages = prunedAndCompressed(prepared.messages(), agent, conversation, prepared.tools());
        // Recall and the withheld skills join the list after compaction and the trim, so both count them here (JF-152).
        var recalled = prepared.assembled().recalledMemories();
        int trailingTokens = ContextWindowManager.reservedTokens(recalled + prepared.withheldSkills(), agent,
                conversation, primary);
        // JCLAW-1232: bearers travel with the list through the rebuild and the trim — see the
        // sibling comment in rewriteSyncMedia.
        var hydrated = new MessageHydrator.Hydration(compressedMessages, prepared.audioBearers(),
                prepared.imageBearers(), prepared.videoBearers());
        var compacted = CompactionGate.maybeCompactAndRebuild(agent, conversation.id, prepared.disabledTools(), primary,
                hydrated, prepared.tools(), trailingTokens);
        var access = MediaAccess.forTurn(agent, prepared.tools());
        var hydration = fitted(compacted, agent, conversation, primary, model, prepared.tools(), access, trailingTokens,
                agent);
        // The clock and recall ride a trailing message instead of the system prompt so
        // the cacheable prefix — and the whole history sitting behind it — stays
        // byte-stable across turns. Injected last, after compaction/trim/media
        // rewrites, so nothing downstream rebuilds the list and drops it.
        var finalMessages = CurrentTimeInjector.inject(hydration.messages(), recalled, prepared.withheldSkills()
                + Objects.toString(CheckListTool.reminder(conversation, hydration.messages()), ""));
        return new PreparedPrologue(prepared.assembled(), prepared.withheldSkills(), finalMessages,
                prepared.tools(), prepared.disabledTools(),
                hydration.audioBearers(), hydration.imageBearers(), hydration.videoBearers(),
                sourceOf(compacted == hydrated ? hydrated.afterDroppingOldest(prepared.messages(), 0) : compacted, agent,
                        conversation, prepared.tools(), access, recalled + prepared.withheldSkills(), finalMessages,
                        hydration.messages().size()));
    }

    /** The source of {@code sent}, whose first {@code fitted} messages came of {@code history}; null unless it is wanted. */
    @SuppressWarnings("java:S107") // the source's parts, less the trailing messages it finds in sent
    static @Nullable RequestSource sourceOf(MessageHydrator.Hydration history, Agent agent, Conversation conversation,
                                            @Nullable List<ToolDef> tools, MediaAccess access, String recalled,
                                            List<ChatMessage> sent, int fitted) {
        return RequestSource.wanted(agent, conversation) ? new RequestSource(agent, conversation, tools, access, history,
                recalled, List.copyOf(sent.subList(fitted, sent.size()))) : null;
    }

    /**
     * {@code history} cut to the window of the model {@code conversation} resolves to on {@code provider}, less
     * {@code reservedTokens}, then its uploads fitted to {@code model}, that model as its provider lists it
     * ({@link #withUploadsFor}): the one builder of a request's history, for the turn's own model and for one that
     * takes a call over ({@link RequestSource}). {@code overviewFrom} is the agent whose own model writes the overview
     * of a new video summary; null for a model taking over, when that model may be the one that failed (JF-838).
     */
    @SuppressWarnings("java:S107") // the trim's surface plus the model the uploads are fitted to
    static MessageHydrator.Hydration fitted(MessageHydrator.Hydration history, Agent agent, Conversation conversation,
                                            LlmProvider provider, @Nullable ModelInfo model,
                                            @Nullable List<ToolDef> tools, MediaAccess access, int reservedTokens,
                                            @Nullable Agent overviewFrom) {
        var trimmed = ContextWindowManager.trimToContextWindow(history, agent, conversation, provider, tools,
                reservedTokens);
        return trimmed.afterDroppingOldest(withUploadsFor(trimmed, overviewFrom, model, access), 0);
    }

    /**
     * {@code hydration}'s messages with their uploads as {@code model}, the model the request goes to, is sent them:
     * audio as its transcript without audio (JCLAW-165), images as their captions without vision (JCLAW-215), a
     * transcript still being written awaited and a missing caption made outside any Tx, and each video spliced in as
     * {@link services.video.VideoUnderstandingDispatcher} gives it for {@code model} (JCLAW-224), not for the agent's
     * own model, which a conversation's {@code /model} pick or a routed turn replaces (JF-866). Runs after compaction
     * and the trim, whose bearers {@code hydration} carries; a model that takes audio and vision waits on no transcript
     * or caption. The passes for sound and pictures skip an upload whose message was deleted since the turn began, so
     * {@link VisionAudioAssembler#forModel} closes, which leaves a note in place of what {@code model} does not take.
     *
     * @param model  as its provider lists it; null for one it does not list, which is sent every upload as text
     * @param access the turn's ({@link MediaAccess#forTurn}), as {@code hydration} was built with
     */
    static List<ChatMessage> withUploadsFor(MessageHydrator.Hydration hydration, @Nullable Agent overviewFrom,
                                            @Nullable ModelInfo model, MediaAccess access) {
        var supportsAudio = model != null && model.supportsAudio();
        var supportsVision = model != null && model.supportsVision();
        var transcribed = VisionAudioAssembler.applyTranscriptsForCapability(hydration.messages(),
                hydration.audioBearers(), supportsAudio, access);
        // The caption and video rebuilds take both flags, so a message they rebuild keeps its transcript and caption.
        var captioned = VisionAudioAssembler.applyCaptionsForCapability(transcribed, hydration.imageBearers(),
                supportsVision, supportsAudio, access);
        var spliced = VisionAudioAssembler.applyVideoForCapability(captioned, hydration.videoBearers(), overviewFrom,
                model, access);
        return VisionAudioAssembler.forModel(spliced, model, access);
    }

    /** The withheld skills name the operator's secrets, so only a turn the owner reads alone is told them (JF-327). */
    static String withheldFor(SystemPromptAssembler.AssembledPrompt assembled, boolean ownerReadsAlone) {
        return ownerReadsAlone ? assembled.withheldSkills() : "";
    }

    // ─── What every turn on a conversation shares, and /compact with it (JF-154) ───

    /** The disabled set a turn on {@code conv} assembles its prompt with: the conversation's tool fence, widened for a guest
     *  and by the tools only another channel carries. */
    static @Nullable Set<String> turnDisabled(Agent agent, Conversation conv, boolean ownerReadsAlone) {
        return ToolRegistry.withChannelTools(agent, ToolRegistry.turnDisabled(agent,
                TaskToolPolicy.allowListOf(conv.enabledToolNames), ownerReadsAlone,
                DangerousActionGate.guestTurnInMainsWorkspace(agent, conv.id)), conv.channelType);
    }

    /**
     * {@code assembled} plus what the conversation carries past the cache boundary: its latest compaction summary
     * (JCLAW-38), for the turns since dropped from the history, and an inherit-mode subagent's spawn-time parent
     * context (JCLAW-268).
     */
    static String turnSystemPrompt(String assembled, Conversation conv) {
        return SessionCompactor.appendParentContextToPrompt(SessionCompactor.appendSummaryToPrompt(assembled, conv,
                offersConversationSearch(conv), userQuote(conv)), conv);
    }

    /**
     * How much of the user's summarized words the prompt quotes. The quote sits in the system prompt, so a guest's
     * words never reach it: none unless the owner alone reads the conversation. A small model keeps its room through
     * {@link SessionCompactor#verbatimUserBudget}, and a paste is quoted as the preview every later turn sends of it.
     */
    static SessionCompactor.UserQuote userQuote(Conversation conv) {
        if (!DangerousActionGate.ownerReadsAlone(conv)) {
            return SessionCompactor.UserQuote.NONE;
        }
        var providerName = ModelResolver.effectiveModelProvider(conv.agent, conv);
        var provider = providerName != null ? ProviderRegistry.get(providerName) : null;
        int window = provider == null ? 0 : ModelResolver.resolveModelInfo(conv.agent, conv, provider)
                .map(ModelInfo::contextWindow).orElse(0);
        return new SessionCompactor.UserQuote(SessionCompactor.verbatimUserBudget(window),
                ToolResultPruner.userPreviewChars(window), offers(conv, CcrRetrieveTool.TOOL_NAME));
    }

    /**
     * Whether a turn on {@code conv} offers {@code conversation_search}: registered, and outside the disabled set its
     * prompt is assembled with ({@link #turnDisabled}), which carries the conversation's fence and the agent's own.
     */
    static boolean offersConversationSearch(Conversation conv) {
        return offers(conv, ConversationSearchTool.TOOL_NAME);
    }

    /** Whether a turn on {@code conv} offers the native tool {@code toolName}, as {@link #offersConversationSearch}. */
    private static boolean offers(Conversation conv, String toolName) {
        if (ToolRegistry.lookupTool(toolName) == null) return false;
        var disabled = turnDisabled(conv.agent, conv,
                DangerousActionGate.ownerReadsAlone(conv));
        return !(disabled != null ? disabled : ToolRegistry.loadDisabledTools(conv.agent)).contains(toolName);
    }

    /**
     * The tool definitions a turn on {@code conv} sends: native tools and each MCP server's handle, inside the
     * conversation's fence, the operator-only ones withheld unless {@code ownerReadsAlone}, and those only another
     * channel carries withheld.
     */
    static List<ToolDef> turnTools(Agent agent, Conversation conv, boolean ownerReadsAlone) {
        return ToolRegistry.forChannel(ToolRegistry.forTurn(TaskToolPolicy.restrictSubagent(
                ToolRegistry.getToolDefsForAgent(agent, conv), conv.enabledToolNames, agent.name), ownerReadsAlone,
                DangerousActionGate.guestTurnInMainsWorkspace(agent, conv.id)), conv.channelType);
    }

    /**
     * {@code messages} as a turn measures and sends them: earlier large tool results stubbed (JF-155), then
     * content-aware compression of tool output (JCLAW-465), before compaction so its check sees the smaller payload.
     * Either names {@code ccr_retrieve} only when {@code tools}, the turn's, offer it.
     */
    static List<ChatMessage> prunedAndCompressed(List<ChatMessage> messages, Agent agent, Conversation conv,
                                                 @Nullable List<ToolDef> tools) {
        var retrievable = CompressionPipeline.retrievable(tools);
        return CompressionPipeline.compress(ToolResultPruner.prune(messages, agent, conv, retrievable), agent, conv,
                retrievable);
    }
}
