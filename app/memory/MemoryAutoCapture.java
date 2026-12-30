package memory;

import agents.BackgroundCompletion;
import agents.DangerousActionGate;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.ProviderRegistry;
import llm.ReplyJson;
import llm.routing.ModelRouter;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.Memory;
import models.MemoryAuthorType;
import models.MemoryScope;
import models.Message;
import models.MessageRole;
import models.Prompt;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.LoadTestRunner;
import services.SessionCompactor;
import services.TimezoneResolver;
import services.Tx;
import services.WorkspaceFiles;
import services.search.IdFilter;
import utils.AppClock;
import utils.CircuitBreaker;
import utils.CircuitBreakers;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Memory auto-capture (JCLAW-39). After a conversation turn completes, an
 * LLM extractor pulls durable, reusable memories from the turn and stores them
 * — no explicit "save" call from the agent. The pipeline mirrors
 * {@link SessionCompactor}: functional {@link Extractor}/{@link Consolidator}
 * seams keep the LLM calls testable, and the phases are ordered so no DB
 * transaction is held during a slow LLM call or embedding round-trip (gate → extract (no Tx) → parse →
 * plan (Tx) → consolidation judge (no Tx) → persist + supersede (Tx) → embed (no Tx)).
 *
 * <p>Design notes, grounded in 2025–26 agent-memory best practice:
 * <ul>
 *   <li><b>Non-blocking.</b> {@link #captureAsync} runs on a dedicated virtual
 *       thread spawned after the reply is persisted, so capture never adds
 *       latency to the response.</li>
 *   <li><b>Attention gating</b> ({@link MemoryAttentionGate}) keeps trivial
 *       turns off the (billable) extraction path.</li>
 *   <li><b>Resilience.</b> The extraction call is guarded by a
 *       {@link CircuitBreaker}; when it trips, capture is suspended <em>and
 *       logged</em> (the turn is already durable as Message rows) rather than
 *       silently dropped.</li>
 *   <li><b>Consolidation, not append.</b> Each candidate is deduplicated against a
 *       pool of the agent's recent memories plus a retrieval neighborhood, by the
 *       deterministic {@link MemorySimilarity} test — a NOOP when a near-duplicate
 *       already exists anywhere in the store. Beyond the NOOP, a batched
 *       {@link Consolidator} judge (JCLAW-525) marks same-subject older
 *       memories superseded — never hard-deleted — when a new write updates or
 *       contradicts them. The judge only pairs subjects; recency is resolved
 *       by deterministic serial comparison, never by the LLM. Recency alone is
 *       not enough to replace a row, though: a survivor must also carry a
 *       comparable amount of content, or a thinner restatement of a stored fact
 *       supersedes the fuller one and the difference is lost (JCLAW-1050).</li>
 *   <li><b>Cheap extraction.</b> The extractor model is configurable per agent
 *       in its Memory section; operators should point it at a cheap
 *       model. It falls back to the agent's effective model when unset.</li>
 * </ul>
 */
public final class MemoryAutoCapture {

    private MemoryAutoCapture() {}

    private static final String EVENT_CATEGORY = "memory";

    // Field names in the extractor's JSON output (see EXTRACTION_INSTRUCTIONS).
    private static final String KEY_MEMORIES = "memories";
    private static final String KEY_TEXT = "text";
    private static final String KEY_CATEGORY = "category";
    private static final String KEY_IMPORTANCE = "importance";
    private static final String KEY_QUESTIONS = "questions";
    private static final String KEY_OWNER_NAME = "ownerName";

    // Field names in the consolidation judge's output (see CONSOLIDATION_INSTRUCTIONS).
    private static final String KEY_SUPERSESSIONS = "supersessions";
    private static final String KEY_NEW = "new";
    private static final String KEY_OLD = "old";
    private static final String KEY_EXTENSIONS = "extensions";
    private static final String KEY_EXTENDS = "extends";

    /** How far {@link #liveHead} follows {@code supersededById} before giving up on a chain. */
    private static final int MAX_HEAD_HOPS = 20;

    /**
     * Functional seam for the extraction LLM call (mirrors
     * {@link SessionCompactor.Summarizer}). Production passes a lambda over
     * {@code LlmProvider.chat}; tests inject a canned JSON string.
     */
    @FunctionalInterface
    public interface Extractor {
        // Production lambda calls LlmProvider.chat which surfaces provider-specific checked exceptions.
        @SuppressWarnings("java:S112")
        @Nullable String extract(List<ChatMessage> messages) throws Exception;
    }

    /**
     * Functional seam for the consolidation-judge LLM call (JCLAW-525). The
     * judge only identifies <em>which</em> same-subject existing memories a new
     * one supersedes — the direction (newer wins) is decided deterministically
     * by serial comparison in {@link #applyPlan}, never by the model (research:
     * LLM recency adjudication ≈7% reliable vs ≈78% for a deterministic max).
     */
    @FunctionalInterface
    public interface Consolidator {
        // Production lambda calls LlmProvider.chat which surfaces provider-specific checked exceptions.
        @SuppressWarnings("java:S112")
        @Nullable String judge(List<ChatMessage> messages) throws Exception;
    }

    public record Candidate(String text, String category, double importance, @Nullable String retrievalKey) {
        public Candidate(String text, String category, double importance) {
            this(text, category, importance, null);
        }
    }

    /** Snapshot of a stored memory the consolidation judge may pair against. */
    public record Existing(Long id, String text) {}

    /**
     * Output of the plan phase: the candidates that will be stored (after the
     * deterministic near-dup NOOP and per-turn cap) plus the same-subject
     * shortlist — active memories below the dup threshold whose token-Jaccard
     * overlap with a survivor, or share of its content words, reaches the
     * configured minimum, i.e. plausibly the same subject with changed content.
     *
     * <p>{@code overflow} counts candidates the {@code maxPerTurn} cut never examined. It is
     * reported because it is the one loss in this pipeline with no other trace: a duplicate
     * is logged where it is dropped, but a candidate past the cut simply never appears.
     */
    public record ConsolidationPlan(List<Candidate> survivors, List<Existing> shortlist, int overflow) {}

    /**
     * The judge's verdict: {@code survivor index → superseded shortlist indices}, and
     * {@code survivor index → the shortlist index it extends} (GH-15).
     */
    private record Judgment(Map<Integer, List<Integer>> supersessions, Map<Integer, Integer> extensions) {
        static final Judgment NONE = new Judgment(Map.of(), Map.of());
    }

    public record CaptureResult(int captured, int skipped, @Nullable String skipReason) {
        static CaptureResult skipped(String reason) {
            return new CaptureResult(0, 0, reason);
        }
    }

    /** One lock per agent id (JCLAW-965). Bounded by the agent count, so never reaped. */
    private static final ConcurrentMap<String, ReentrantLock> CAPTURE_LOCKS = new ConcurrentHashMap<>();

    // Test mode never captures, so this records, per conversation, the source its latest turn's capture would cite.
    private static final ConcurrentMap<Long, Function<String, MemoryProvenance>> CAPTURE_SOURCES_FOR_TEST =
            new ConcurrentHashMap<>();

    /** Whether a turn in {@code conversationId} reached {@link #captureAsync} with a capturable exchange. */
    public static boolean captureRequestedForTest(Long conversationId) {
        return CAPTURE_SOURCES_FOR_TEST.containsKey(conversationId);
    }

    /**
     * The provenance, keyed by the capture model, that the latest capture requested in {@code conversationId} would
     * store; null when no turn requested one.
     */
    public static @Nullable Function<String, MemoryProvenance> captureSourceForTest(Long conversationId) {
        return CAPTURE_SOURCES_FOR_TEST.get(conversationId);
    }

    /** The lock capture holds for an agent's whole run; anything else rewriting that agent's memories takes it too. */
    static ReentrantLock captureLock(String agentKey) {
        return CAPTURE_LOCKS.computeIfAbsent(agentKey, _ -> new ReentrantLock());
    }

    /** Long enough to outlast a normal capture, short enough that a stuck one cannot
     *  block every later turn for this agent. Configurable so a test can drive the
     *  contended path without stalling for the production default. */
    private static long captureLockWaitSeconds() {
        return ConfigService.getInt("memory.autocapture.lockWaitSeconds", 30);
    }

    // Shared breaker for the production async path. Plain default tuning (no DB
    // read at class-load); tests inject their own instance so they never trip
    // this process-global one, which outlives a test.
    private static final CircuitBreaker SHARED_BREAKER = new CircuitBreaker(20, 0.5, 5, 30_000L);

    /**
     * @param fallback where the extraction goes when {@code provider}'s breaker refuses it
     *                 (JCLAW-1193): the agent's fallback, unless the agent has its own
     *                 auto-capture override, in which case that override is the whole choice
     */
    public record ExtractContext(LlmProvider provider, String modelId, @Nullable String channelType,
                                 LlmProvider.@Nullable Fallback fallback) {}

    /** The agent's fallback for an extraction, or null when an auto-capture override is the whole choice. Public for the test tree. */
    public static LlmProvider.@Nullable Fallback resolveFallback(Agent agent) {
        return agent.memoryAutocaptureProvider == null ? LlmProvider.Fallback.forAgent(agent) : null;
    }

    /**
     * JCLAW-1193: a background extraction must not spend a HALF_OPEN permit the next user turn
     * is waiting on — and a failed one re-opens a breaker the user's probe had just passed.
     * The user's turn is the probe; capture stands aside until the breaker has decided.
     */
    public static boolean providerIsProbing(LlmProvider provider) {
        return CircuitBreakers.find(LlmResilience.breakerName(provider.config().name()))
                .filter(b -> b.state() == CircuitBreaker.State.HALF_OPEN)
                .isPresent();
    }

    /** One extraction or judge call under the context's provider, failing over when its breaker refuses. */
    public static @Nullable String chatText(ExtractContext ctx, List<ChatMessage> msgs, int maxOutput) {
        return SessionCompactor.firstChoiceText(LlmProvider.chatWithFailover(
                ctx.provider(), ctx.fallback(), ctx.modelId(), msgs, List.of(), maxOutput, null, ctx.channelType()));
    }

    /**
     * Resolve the provider, model and channel for a capture, or {@code null} when the
     * turn cannot be captured.
     *
     * <p>JCLAW-928: logs the two anomalous reasons. Every other exit from this pipeline
     * already logs — the gate, an open breaker, an extraction failure, and the terminal
     * {@link #logged} call — so a bare {@code return} here was the one path that made
     * "capture found only duplicates" and "capture never ran" produce identical
     * evidence, which is none. An ineligible channel stays silent because that is by
     * design (JCLAW-866) and would otherwise log on every voice turn.
     *
     * <p>Split out of the async plumbing for the same reason {@link #captureEligible}
     * is: {@link #captureAsync} returns early in test mode, so anything left inside its
     * virtual thread is unreachable from a unit test. Public because the test tree
     * compiles into the default package. Must run inside a transaction — it reads the
     * Conversation.
     */
    public static @Nullable ExtractContext resolveExtractContext(Agent agent, Long conversationId, String agentName) {
        var conv = ConversationService.findById(conversationId);
        if (conv == null) {
            EventLogger.warn(EVENT_CATEGORY, agentName, null,
                    "Auto-capture skipped: conversation %d not found".formatted(conversationId));
            return null;
        }
        if (!channelEligible(conv.channelType)) return null;
        var ctx = extractContext(agent, conv.channelType);
        if (ctx == null) {
            EventLogger.warn(EVENT_CATEGORY, agentName, conv.channelType,
                    "Auto-capture skipped: no LLM provider available");
        }
        return ctx;
    }

    // ─── Async entry point (hooked from AgentRunner) ─────────────────────────

    /**
     * Fire-and-forget capture for a just-completed turn. Spawns a virtual thread
     * so the reply is never blocked, resolves the provider/model, and runs the
     * pipeline. No-op in test mode, when disabled, or when the turn has no
     * usable content or answers no words of the operator's ({@link #chatTurnSource}).
     *
     * @param requestId the USER row the turn answers ({@link #chatTurnSource})
     */
    public static void captureAsync(Agent agent, Long conversationId, @Nullable Long requestId, String userMessage,
                                    String assistantResponse) {
        if (agent == null || conversationId == null) return;
        if (userMessage == null || userMessage.isBlank()
                || assistantResponse == null || assistantResponse.isBlank()) return;
        // JCLAW-539 (skip subagents) + JCLAW-534 (per-agent enable, on by
        // default): the agent-level eligibility gate, factored out so it's
        // unit-testable without the async / test-mode plumbing below. First, so
        // a turn that would capture nothing reads no conversation.
        if (!captureEligible(agent)) return;
        // Read before forking: the sender trust is a thread-local the memory-capture thread must not be trusted to
        // inherit.
        final var turnSource = Tx.run(() -> chatTurnSource(conversationId, requestId));
        if (turnSource == null) {
            EventLogger.info(EVENT_CATEGORY, agent.name, null, ("Auto-capture skipped: conversation %d's turn answered"
                    + " a side conversation's included answer, whose words are the side's, not the operator's")
                    .formatted(conversationId));
            return;
        }
        if (Play.runningInTestMode()) {
            CAPTURE_SOURCES_FOR_TEST.put(conversationId, turnSource);
            return;
        }

        // Memory is partitioned on the immutable agent id, not the mutable name
        // (JCLAW-531): a rename must not strand prior memories, and a name later
        // reused by a different agent must not inherit them. The human-readable
        // name still rides along purely for the event-log agent column.
        final var agentKey = String.valueOf(agent.id);
        final var agentName = agent.name;
        Thread.ofVirtual().name("memory-capture").start(() -> {
            try {
                // Snapshot provider/model/channel under a short Tx — no Tx is held
                // during the LLM call below.
                var ctx = Tx.run(() -> resolveExtractContext(agent, conversationId, agentName));
                if (ctx == null) return;
                var prompt = Tx.run(() -> savedPromptBehind(userMessage));
                if (prompt != null) {
                    EventLogger.info(EVENT_CATEGORY, agentName, ctx.channelType(),
                            "Auto-capture skipped: the turn is the text of saved prompt %d (%s), which keeps its instructions"
                                    .formatted(prompt.id(), prompt.title()));
                    return;
                }
                if (providerIsProbing(ctx.provider())) {
                    EventLogger.info(EVENT_CATEGORY, agentName, ctx.channelType(),
                            "Auto-capture skipped: provider %s is probing its circuit breaker; the next turn is the probe"
                                    .formatted(ctx.provider().config().name()));
                    return;
                }

                int maxOutput = ConfigService.getInt("memory.autocapture.maxTokens", 1024);
                Extractor extractor = msgs -> chatText(ctx, msgs, maxOutput);
                // JCLAW-525: the consolidation judge rides the same (cheap)
                // capture model — it sees only short memory texts.
                int judgeOutput = ConfigService.getInt("memory.consolidation.maxTokens", 512);
                Consolidator consolidator = msgs -> chatText(ctx, msgs, judgeOutput);

                var provenance = turnSource.apply(ctx.modelId());
                capture(agentKey, agentName, userMessage, assistantResponse, extractor, consolidator,
                        SHARED_BREAKER, provenance);
            } catch (Exception e) {
                EventLogger.warn(EVENT_CATEGORY, agentName, null,
                        "Auto-capture failed: %s".formatted(e.getMessage()));
            }
        });
    }

    /**
     * Run one turn through the real capture pipeline, synchronously, with no conversation
     * behind it (JCLAW-942 eval corpus ingestion).
     *
     * <p>Exists so a benchmark corpus can be loaded through the pipeline that is actually
     * under test — the gate, the extractor, all seven content guards, dedup and the
     * consolidation judge — rather than by writing rows straight to the store, which would
     * measure retrieval against memories capture would never have produced.
     *
     * <p><b>Synchronous on purpose, and callers must stay sequential.</b>
     * {@link #captureAsync} spawns a virtual thread per turn and {@link #capture} serializes
     * per agent on {@link #CAPTURE_LOCKS}, skipping rather than queueing when the lock is
     * held. Firing a corpus at the async form would therefore drop most of it as
     * {@code capture_in_flight} and quietly ingest a fraction of what was asked for.
     *
     * <p>Unlike {@code captureAsync} this takes no conversation id, so it resolves the
     * provider from the agent directly and passes a null channel — there is no channel to
     * be ineligible (JCLAW-866 gates voice turns, which a corpus has none of).
     */
    public static CaptureResult captureSync(@Nullable Agent agent, @Nullable String userMessage,
                                            @Nullable String assistantResponse) {
        if (agent == null || userMessage == null || userMessage.isBlank()
                || assistantResponse == null || assistantResponse.isBlank()) {
            return CaptureResult.skipped("empty_turn");
        }
        if (!captureEligible(agent)) {
            return CaptureResult.skipped("ineligible_agent");
        }
        var ctx = extractContext(agent, null);
        if (ctx == null) {
            return CaptureResult.skipped("no_provider");
        }
        int maxOutput = ConfigService.getInt("memory.autocapture.maxTokens", 1024);
        int judgeOutput = ConfigService.getInt("memory.consolidation.maxTokens", 512);
        Extractor extractor = msgs -> chatText(ctx, msgs, maxOutput);
        Consolidator consolidator = msgs -> chatText(ctx, msgs, judgeOutput);
        return capture(String.valueOf(agent.id), agent.name, userMessage, assistantResponse,
                extractor, consolidator, SHARED_BREAKER, MemoryProvenance.extractor(ctx.modelId()));
    }

    /**
     * The chat path's provenance for this turn, keyed by the capture model resolved later. Null when the turn answers a
     * side conversation's answer the operator included (JF-692): its words are the side's agent's, tool and web output
     * included, which stored as the user's turn would be held as what the operator asserted, and which
     * JCLAW-1056's assistant-side filter would drop whole, as no candidate from them touches a user turn.
     * Call on the turn's thread, in a Tx: it reads the sender trust now.
     *
     * @param requestId the USER row the turn answers: the one it saved, else, for a turn that saves none, such as a
     *                  woken turn, the one it read at its start ({@link agents.AgentExecutionSink#requestId}). Null
     *                  when the caller names none: the newest row ({@link #latestUserMessageId}) then stands in, which
     *                  a row saved since, such as an inline child's task, makes another's
     */
    public static @Nullable Function<String, MemoryProvenance> chatTurnSource(Long conversationId,
                                                                             @Nullable Long requestId) {
        var request = requestRow(conversationId, requestId);
        if (request != null && ConversationService.holdsSideAnswer(request.messageKind, request.metadata)) return null;
        var messageId = request == null ? null : request.id;
        var authorType = DangerousActionGate.operatorTurn(conversationId)
                ? MemoryAuthorType.HUMAN_TURN
                : MemoryAuthorType.GUEST_TURN;
        return modelId -> MemoryProvenance.extractor(modelId, authorType).withSource(conversationId, messageId);
    }

    /**
     * The saved prompt whose text {@code userMessage} is ({@link SavedPromptText}), or null. A prompt's instructions
     * belong to the task it runs, and the prompt keeps them; stored as memories, they read as the operator's standing
     * preferences and steer every later request on the subject. Must run inside a transaction.
     */
    public static SavedPromptText.@Nullable Saved savedPromptBehind(String userMessage) {
        List<Prompt> rows = Prompt.findAll();
        var prompts = rows.stream().map(p -> new SavedPromptText.Saved(p.id, p.title, p.content)).toList();
        return SavedPromptText.sentFrom(userMessage, prompts).orElse(null);
    }

    /**
     * The newest USER message in {@code conversationId} in the model's order, by time, since a taken background notice
     * keeps its id; never a notice no turn has taken yet (JF-206), nor a request steered into a turn (JF-205), which
     * joined the turn whose own request the capture reads. Null when it has none. Must run inside a transaction.
     */
    public static @Nullable Long latestUserMessageId(Long conversationId) {
        var latest = latestUserMessage(conversationId);
        return latest == null ? null : latest.id;
    }

    /**
     * The turn's request in a conversation.
     *
     * @param sideActor the {@link MemoryProvenance#side} actor of a side conversation's answer the operator included that
     *                  the turn reads (JF-692): its request's, else the newest steered into it since; null when it reads
     *                  none
     */
    public record TurnRequest(@Nullable Long messageId, @Nullable String sideActor) {}

    /**
     * {@code conversationId}'s {@link TurnRequest}. A request steered into the turn counts here, though never as the
     * turn's own: whatever the model stores after reading a side's answer may rest on it. Must run inside a transaction.
     *
     * @param requestId the USER row the turn answers, as {@link #chatTurnSource} takes it
     */
    public static TurnRequest turnRequest(Long conversationId, @Nullable Long requestId) {
        var request = requestRow(conversationId, requestId);
        if (request == null) return new TurnRequest(null, null);
        if (ConversationService.holdsSideAnswer(request.messageKind, request.metadata)) {
            return new TurnRequest(request.id, sideActor(request));
        }
        List<Message> steered = Message.find("conversation.id = ?1 AND role = ?2 AND messageKind IN (?3, ?4)"
                        + " AND (createdAt > ?5 OR (createdAt = ?5 AND id > ?6)) ORDER BY createdAt DESC, id DESC",
                conversationId, MessageRole.USER.value, ConversationQueue.SteerForm.REDIRECT.messageKind,
                ConversationQueue.SteerForm.ASK.messageKind, request.createdAt, request.id).fetch();
        return new TurnRequest(request.id, steered.stream()
                .filter(m -> ConversationService.holdsSideAnswer(m.messageKind, m.metadata))
                .findFirst().map(MemoryAutoCapture::sideActor).orElse(null));
    }

    private static String sideActor(Message row) {
        var included = ConversationService.includedAnswer(row.messageKind, row.metadata);
        return MemoryProvenance.side(included == null ? null : included.sideId());
    }

    /**
     * The row {@code requestId} names, or the newest when it is null. A turn reads the row it names because the newest
     * can be another's: an inline subagent saves its task in its parent's conversation mid-turn,
     * and the streaming engine captures after releasing the conversation, when a message queued behind the turn may
     * already be saved (JF-76).
     */
    private static @Nullable Message requestRow(Long conversationId, @Nullable Long requestId) {
        return requestId == null ? latestUserMessage(conversationId) : Message.findById(requestId);
    }

    /** The row {@link #latestUserMessageId} names. */
    private static @Nullable Message latestUserMessage(Long conversationId) {
        var held = BackgroundCompletion.untaken(conversationId);
        List<Message> newest = Message.find("conversation.id = ?1 AND role = ?2"
                        + " AND (messageKind IS NULL OR messageKind NOT IN (?3, ?4)) ORDER BY createdAt DESC, id DESC",
                conversationId, MessageRole.USER.value, ConversationQueue.SteerForm.REDIRECT.messageKind,
                ConversationQueue.SteerForm.ASK.messageKind).fetch(held.size() + 1);
        return newest.stream().filter(m -> !held.contains(m.id)).findFirst().orElse(null);
    }

    /**
     * The benchmark agents are excluded from capture (JCLAW-942). Their turns are generated
     * traffic, so anything distilled from them is a memory of a load test: a run left
     * five rows in the store, which then rank against real recalls. It also cost the
     * run — capture fires per turn against whatever the agent is pointed at, and in
     * mock mode that is the mock, which answers with chat text rather than extraction
     * JSON. One run logged 31 parse failures and 370 turns suspended behind the
     * circuit breaker those failures tripped, all of it DB writes on the path being
     * measured. {@code ToolRegistry.getToolDefsForAgent} already withholds the memory
     * tool from them by the same reasoning; this closes the passive half.
     */
    private static boolean isBenchmarkAgent(Agent agent) {
        return LoadTestRunner.LOADTEST_AGENT_NAME.equals(agent.name)
                || LoadTestRunner.LOADTEST_TOOLS_AGENT_NAME.equals(agent.name);
    }

    /**
     * Whether a just-completed turn on {@code agent} is eligible for auto-capture,
     * independent of the async / test-mode plumbing in {@link #captureAsync}.
     * Capture is for operator-facing (root) agents only — subagents process
     * delegated work, not the operator's own turns (JCLAW-539) — and only when the
     * agent has auto-capture enabled (JCLAW-534, on by default).
     */
    public static boolean captureEligible(Agent agent) {
        return agent != null
                && !agent.isSubagent()
                && !isBenchmarkAgent(agent)
                && agent.memoryAutocaptureEnabled;
    }

    /**
     * Whether a turn on {@code channelType} may be auto-captured (JCLAW-866).
     *
     * <p>Voice is excluded. Those sessions are ephemeral by design — JCLAW-862
     * gives each its own conversation and JCLAW-864 deletes it when the dialog
     * closes — while memories are partitioned by agent, not conversation. Capturing
     * would leave a permanent derivative of a transcript the operator was told
     * would vanish, shaping later answers from a source they can no longer inspect.
     *
     * <p>Scoped to <em>auto</em>-capture only. The {@code memory} tool (JCLAW-919) still
     * works during a voice conversation: an explicit "remember this" is an instruction,
     * not the passive distillation being withheld here.
     *
     * <p>Split out rather than inlined at the call site because {@code captureAsync}
     * returns early in test mode, so anything buried in its virtual thread is
     * unreachable from a unit test — the same reason {@link #captureEligible} was
     * factored out. An unknown or null channel stays eligible: capture has always
     * been the default and a channel we don't recognize is not a reason to drop it.
     */
    public static boolean channelEligible(@Nullable String channelType) {
        return !ChannelType.VOICE.value.equalsIgnoreCase(channelType);
    }

    // JCLAW-534: the extractor runs on the agent's per-agent autocapture model —
    // the agent's default model unless an operator set an explicit override in the
    // agent's Memory section. No global model knob. An agent on the model router
    // (JCLAW-1222) extracts on the router's chat-class model. When that provider is not
    // configured the agent's own fallback extracts, never the first provider configured.
    private static @Nullable ExtractContext extractContext(Agent agent, @Nullable String channelType) {
        var target = ModelRouter.concrete(agent.autocaptureProviderEffective(), agent.autocaptureModelEffective());
        var provider = target != null ? ProviderRegistry.get(target.provider()) : null;
        var fallback = resolveFallback(agent);
        if (provider != null) return new ExtractContext(provider, resolveModelId(agent), channelType, fallback);
        return fallback != null ? new ExtractContext(fallback.provider(), fallback.modelId(), channelType, null) : null;
    }

    private static String resolveModelId(Agent agent) {
        var target = ModelRouter.concrete(agent.autocaptureProviderEffective(), agent.autocaptureModelEffective());
        return target != null ? target.modelId() : agent.autocaptureModelEffective();
    }

    // ─── Testable core pipeline ──────────────────────────────────────────────

    /**
     * Core capture pipeline, testable via the injected {@code extractor} and
     * {@code breaker}: heuristic gate → breaker-guarded extraction → JSON parse →
     * dedup → persist. Never throws; returns a {@link CaptureResult} describing
     * the outcome.
     *
     * <p>{@code agentKey} is the immutable memory partition key (the agent id);
     * {@code agentName} is the human-readable label used only for the event-log
     * agent column (JCLAW-531). In tests with no Agent entity the two may be the
     * same string.
     */
    public static CaptureResult capture(String agentKey, String agentName, String userMessage,
                                        String assistantResponse, Extractor extractor, CircuitBreaker breaker) {
        return capture(agentKey, agentName, userMessage, assistantResponse, extractor, null, breaker);
    }

    /**
     * As the six-arg overload, with a {@link Consolidator} for the supersession
     * judge (JCLAW-525). {@code null} skips consolidation entirely — candidates
     * are stored append-only, the pre-525 behavior.
     */
    public static CaptureResult capture(String agentKey, String agentName, String userMessage,
                                        String assistantResponse, Extractor extractor,
                                        @Nullable Consolidator consolidator, CircuitBreaker breaker) {
        return capture(agentKey, agentName, userMessage, assistantResponse, extractor, consolidator, breaker,
                MemoryProvenance.extractor("unknown"));
    }

    /**
     * As the seven-arg overload, stamping every stored row with {@code provenance}
     * (JCLAW-1318) — the extractor actor and, on the chat path, the source turn.
     */
    public static CaptureResult capture(String agentKey, String agentName, String userMessage,
                                        String assistantResponse, Extractor extractor,
                                        @Nullable Consolidator consolidator, CircuitBreaker breaker,
                                        MemoryProvenance provenance) {
        var gate = MemoryAttentionGate.evaluate(userMessage);
        if (!gate.proceed()) {
            return logged(agentName, CaptureResult.skipped(gate.resolvedReason()));
        }

        if (!breaker.allowRequest()) {
            // Suspend but LOG — the turn is already durable as Message rows, so a
            // future reprocessing pass could revisit it. Never a silent drop.
            EventLogger.warn(EVENT_CATEGORY, agentName, null,
                    "Auto-capture suspended (circuit breaker %s)".formatted(breaker.state()));
            return CaptureResult.skipped("breaker_open");
        }

        String raw;
        try {
            var subject = MemorySubject.directive(WorkspaceFiles.ownerName(agentName), provenance.authorType(), userMessage);
            var messages = List.<ChatMessage>of(
                    ChatMessage.system(EXTRACTION_INSTRUCTIONS + "\n" + subject),
                    ChatMessage.user(userMessage.strip()),
                    ChatMessage.assistant(assistantResponse.strip()),
                    ChatMessage.user(EXTRACTION_REQUEST));
            raw = extractor.extract(messages);
            breaker.recordSuccess();
        } catch (Exception e) {
            breaker.recordFailure();
            EventLogger.warn(EVENT_CATEGORY, agentName, null,
                    "Auto-capture extraction failed: %s".formatted(e.getMessage()));
            return CaptureResult.skipped("extraction_error");
        }

        // JCLAW-964: bound the extractor's output before anything expensive reads it.
        // semanticDuplicateIndices embeds EVERY candidate over HTTP and plan runs one FTS
        // search plus a hydration per candidate, both ahead of the maxPerTurn cut — so a
        // degenerate extractor returning 200 one-sentence candidates (a known failure mode
        // for cheap models on long turns) became 200 embedding round-trips and 200 searches
        // for a turn that can store at most maxPerTurn of them. A ceiling, NOT maxPerTurn
        // itself: that caps SURVIVORS after dedup, so applying it here would silently store
        // fewer memories whenever a batch contained duplicates.
        int maxCandidates = ConfigService.getInt("memory.autocapture.maxCandidates", 25);
        List<Candidate> parsed = dedupeWithinBatch(parseCandidates(agentName, raw));
        // The owner's name lives on USER.md's Name line, never in memory; a guest's turn cannot set it,
        // nor write the core tier, which loads into every chat (JF-147).
        if (provenance.authorType() != MemoryAuthorType.GUEST_TURN) parsed = takeOwnerName(agentName, raw, parsed);
        else parsed = parsed.stream().map(MemoryAutoCapture::belowCore).toList();
        if (parsed.size() > maxCandidates) {
            EventLogger.warn(EVENT_CATEGORY, agentName, null,
                    "Extractor returned %d candidates; capping at %d".formatted(parsed.size(), maxCandidates));
            parsed = parsed.subList(0, maxCandidates);
        }
        List<Candidate> deduped = parsed;

        final List<Candidate> filtered =
                applySafetyFilters(deduped, agentKey, agentName, userMessage, assistantResponse);
        // JCLAW-1383: after the filters, so they judge the extractor's own words; before semantic dedup, plan and the judge.
        final List<Candidate> kept;
        if (filtered.isEmpty()) {
            kept = filtered;
        } else {
            var anchor = captureAnchor(provenance);
            var rewritten = filtered.stream().map(c -> new Candidate(AbsoluteDates.rewrite(c.text(), anchor),
                    c.category(), c.importance(), c.retrievalKey())).toList();
            // The memory tool logs the stored, absolute text, so the raw relative probe above misses it.
            var survivors = new ArrayList<Candidate>();
            IntStream.range(0, rewritten.size()).forEach(i -> {
                var c = rewritten.get(i);
                if (c.text().equals(filtered.get(i).text())
                        || !MemoryForgetLog.recentlyForgotten(agentKey, c.text())) {
                    survivors.add(c);
                }
            });
            int forgotten = rewritten.size() - survivors.size();
            if (forgotten > 0) {
                EventLogger.info(EVENT_CATEGORY, agentName, null,
                        "Dropped %d candidate memory(ies) the operator just asked to forget".formatted(forgotten));
            }
            kept = survivors;
        }

        // JCLAW-942: the maxPerTurn cut in plan() keeps the first survivors in list order, so
        // that order has to mean something. The extractor scores every candidate for
        // importance and nothing read it: a turn stating six durable facts stored whichever
        // five the model happened to emit first. Measured on a live 751-turn agent, the cap
        // bound on 79 turns and discarded leftovers on 56. Sorted here rather than in plan()
        // because semanticDuplicateIndices returns indices into this list. Stable, so equal
        // importance keeps emission order.
        final List<Candidate> ranked = kept.stream()
                .sorted(Comparator.comparingDouble(Candidate::importance).reversed())
                .toList();

        if (ranked.isEmpty()) {
            // Two different failures, and conflating them hid which one was happening: the
            // extractor finding nothing durable is the ordinary case, every candidate being
            // refused by the filters above is the one worth investigating.
            return logged(agentName,
                    CaptureResult.skipped(deduped.isEmpty() ? "no_candidates" : "all_filtered"));
        }

        int maxPerTurn = ConfigService.getInt("memory.autocapture.maxPerTurn", 5);
        double dupThreshold = ConfigService.getDouble("memory.autocapture.dedup.threshold", 0.85);
        int dedupScan = ConfigService.getInt("memory.autocapture.dedup.scanLimit", 100);

        // JCLAW-525 split the old single-Tx persist into plan (Tx) → judge
        // (LLM, no Tx) → apply (Tx), preserving the "no Tx held during an LLM
        // call" invariant the pipeline is built around. JCLAW-922 adds the
        // semantic pass ahead of plan for the same reason: it embeds each
        // candidate, and that round-trip must not run inside the plan Tx.
        // JCLAW-965: everything below is check-then-act across three transactions with an LLM
        // judge call in the middle, and captureAsync spawns an unsynchronized virtual thread
        // per turn. Two turns for one agent — web chat and Telegram, say — could both find
        // nothing matching and both store the same fact; Memory's @Table declares only
        // non-unique indexes, so the DB cannot reject the second write either. The
        // consolidation judge does not rescue it: identical rows are not "same subject,
        // changed content". Serialize per agent across the whole window.
        var lock = captureLock(agentKey);
        boolean held;
        try {
            held = lock.tryLock(captureLockWaitSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return logged(agentName, CaptureResult.skipped("interrupted"));
        }
        if (!held) {
            // Skip rather than queue: the wait is behind a judge call of unbounded duration,
            // and the turn stays durable as Message rows for a future reprocessing pass.
            return logged(agentName, CaptureResult.skipped("capture_in_flight"));
        }
        try {
            // One turn corroborates a stored row at most once, across both dedup tiers.
            var corroborated = new HashSet<Long>();
            boolean mayCorroborate = provenance.mayCorroborate();
            var scope = Tx.run(() -> writeScope(agentKey, provenance));
            // Loaded once for every candidate's lookups in both dedup tiers.
            var filter = Tx.run(() -> searchFilter(agentKey, scope));
            var semanticDupes = semanticDuplicateIndices(agentKey, agentName, ranked, corroborated, mayCorroborate,
                    scope, filter);
            var plan = Tx.run(() -> plan(agentKey, ranked, maxPerTurn, dupThreshold, dedupScan, semanticDupes,
                    corroborated, mayCorroborate, scope, filter));
            if (plan.overflow() > 0) {
                EventLogger.info(EVENT_CATEGORY, agentName, null,
                        ("Turn yielded more than the %d-memory per-turn cap — %d lower-importance "
                                + "candidate(s) not stored").formatted(maxPerTurn, plan.overflow()));
            }
            var judgment = judge(agentName, plan, consolidator, breaker);
            // Persist the survivor rows inside the apply Tx (capturing their ids), then
            // generate + write their embeddings AFTER it commits — the embedding HTTP
            // round-trip must never run inside the write tx (same "slow call OUTSIDE the
            // Tx" ordering as extract/judge above; the vector leg otherwise pinned one
            // pooled connection across up to maxPerTurn sequential embedding calls).
            var storedIds = Tx.run(() -> applyPlan(agentKey, agentName, plan, judgment, provenance));
            int embedded = embedStored(storedIds);
            if (embedded < storedIds.size()) {
                // Distinct from "Auto-capture failed", which reads as "nothing was captured".
                // Every row here IS stored and keyword-searchable; some lack a vector.
                EventLogger.warn(EVENT_CATEGORY, agentName, null,
                        "Auto-capture stored %d memory(ies) but embedded only %d"
                                .formatted(storedIds.size(), embedded));
            }
            return logged(agentName, new CaptureResult(storedIds.size(),
                    ranked.size() - storedIds.size(), null));
        } finally {
            lock.unlock();
        }
    }

    private static Candidate belowCore(Candidate c) {
        return MemoryCategory.CORE.label.equals(c.category())
                ? new Candidate(c.text(), MemoryCategory.FACT.label, c.importance(), c.retrievalKey())
                : c;
    }

    /** What this turn's candidates are compared against: see {@link MemoryScope#forWrite}. Must run inside a transaction. */
    private static MemoryScope writeScope(String agentKey, MemoryProvenance provenance) {
        var sourceId = provenance.sourceConversationId();
        Conversation source = sourceId == null ? null : Conversation.findById(sourceId);
        return MemoryScope.forWrite(provenance.authorType(), source, agentOf(agentKey));
    }

    private static @Nullable Agent agentOf(String agentKey) {
        try {
            return Agent.findById(Long.valueOf(agentKey.strip()));
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static IdFilter searchFilter(String agentKey, MemoryScope scope) {
        try {
            return Memory.searchFilter(Long.valueOf(agentKey.strip()), scope);
        } catch (NumberFormatException _) {
            return IdFilter.NONE;
        }
    }

    /** The app-zone day of the source message, else of now: what a relative date in the turn was said against. */
    private static LocalDate captureAnchor(MemoryProvenance provenance) {
        var messageId = provenance.sourceMessageId();
        @Nullable Instant said = null;
        if (messageId != null) {
            said = Tx.run(() -> {
                Message source = Message.findById(messageId);
                return source == null ? null : source.createdAt;
            });
        }
        return LocalDate.ofInstant(said != null ? said : AppClock.now(), TimezoneResolver.appZone());
    }

    /** Writes a name the turn states to USER.md and drops the candidates stating the owner's old or new name. */
    private static List<Candidate> takeOwnerName(String agentName, @Nullable String raw, List<Candidate> parsed) {
        // Both names: "Priya prefers to be called Pia" states the name the turn has just replaced.
        var before = WorkspaceFiles.ownerName(agentName);
        var stated = parseOwnerName(raw);
        if (stated != null && MemorySubject.isNameShaped(stated)) WorkspaceFiles.setOwnerName(agentName, stated);
        var after = WorkspaceFiles.ownerName(agentName);
        return parsed.stream()
                .filter(c -> !MemorySubject.statesOwnerName(c.text(), before) && !MemorySubject.statesOwnerName(c.text(), after))
                .toList();
    }

    /**
     * One deterministic pre-storage filter: the shape it refuses, and how a drop is
     * reported. {@code security} routes the drop to {@code warn} rather than {@code info}.
     */
    private record SafetyFilter(Predicate<Candidate> refuses, boolean security, String dropped) {}

    /**
     * The safety filters, in application order.
     *
     * <p>Each entry catches a shape the entries around it are structurally unable to see, so
     * none subsumes another and none may be merged — the per-entry notes record which
     * distinction each one turns on. Adding an eighth is a new row here, nothing else.
     */
    private static List<SafetyFilter> safetyFilters(String agentKey, String userMessage,
                                                    String assistantResponse) {
        return List.of(
                // JCLAW-535: never persist credentials, even when the extractor ignores the prompt.
                new SafetyFilter(c -> MemorySafety.looksLikeSecret(c.text()), true,
                        "containing apparent secrets"),
                // JCLAW-553: stored text is re-injected into every future system prompt.
                new SafetyFilter(c -> MemorySafety.looksLikeInjection(c.text()), true,
                        "containing apparent injection payloads"),
                // JCLAW-919: the turn asking to forget a fact states it, so capture re-learns it.
                new SafetyFilter(c -> MemoryForgetLog.recentlyForgotten(agentKey, c.text()), false,
                        "the operator just asked to forget"),
                // JCLAW-1048: restates the request, not the deleted fact, so the entry above misses it.
                new SafetyFilter(c -> MemorySafety.looksLikeForgetRequest(c.text()), false,
                        "recording a request to forget"),
                // JCLAW-1051: "use the recall action of its memory tool" ranked above the real fact.
                // Carries no removal verb, so JCLAW-1048's test cannot see it, and vice versa.
                new SafetyFilter(c -> MemorySafety.looksLikeToolInstruction(c.text()), false,
                        "recording a memory-tool instruction"),
                // JCLAW-1055: "forget my dentist's name" stored "The user has a dentist." — neither
                // removal verb nor tool name, so it is read against the turn rather than alone.
                new SafetyFilter(c -> MemorySafety.assertsOnlyPresupposition(userMessage, c.text()), false,
                        "the turn only presupposed"),
                // JCLAW-1056: substance from the assistant turn, which carries tool output. Fires
                // precisely when the candidate touches nothing in the user turn — the inverse of above.
                new SafetyFilter(
                        c -> MemorySafety.assertsOnlyAssistantContent(userMessage, assistantResponse, c.text()),
                        false, "sourced from the assistant turn"));
    }

    /** Run {@link #safetyFilters} in order, logging each filter's drop count once. */
    private static List<Candidate> applySafetyFilters(List<Candidate> candidates, String agentKey,
                                                      String agentName, String userMessage,
                                                      String assistantResponse) {
        var kept = candidates;
        for (var filter : safetyFilters(agentKey, userMessage, assistantResponse)) {
            var survivors = kept.stream().filter(c -> !filter.refuses().test(c)).toList();
            int dropped = kept.size() - survivors.size();
            if (dropped > 0) {
                var message = "Dropped %d candidate memory(ies) %s".formatted(dropped, filter.dropped());
                if (filter.security()) {
                    EventLogger.warn(EVENT_CATEGORY, agentName, null, message);
                } else {
                    EventLogger.info(EVENT_CATEGORY, agentName, null, message);
                }
            }
            kept = survivors;
        }
        return kept;
    }


    /**
     * Semantic dedup phase (no Tx): which candidate indices already have a
     * near-identical memory stored, judged by embedding cosine rather than shared
     * wording (JCLAW-922). This is the tier the lexical rule cannot reach — a
     * restatement like "scheduled for the last Friday" against "recurring ... on the
     * last Friday" shares too few tokens for any safe lexical threshold.
     *
     * <p>Runs before {@link #plan} and outside its transaction because
     * {@link MemoryStore#semanticNeighbors} embeds each candidate. Fail-open at
     * every level: disabled by config, vector memory off, no embedding provider, or
     * a lookup error all yield no semantic drops and the lexical rule stands alone.
     */
    private static Set<Integer> semanticDuplicateIndices(String agentKey, String agentName,
                                                         List<Candidate> candidates, Set<Long> corroborated,
                                                         boolean mayCorroborate, MemoryScope scope,
                                                         IdFilter filter) {
        if (!ConfigService.getBoolean("memory.autocapture.dedup.semantic.enabled", true)) return Set.of();
        double minCosine = ConfigService.getDouble("memory.autocapture.dedup.cosineThreshold", 0.90);
        int limit = ConfigService.getInt("memory.autocapture.dedup.semanticLimit", 5);
        var store = MemoryStoreFactory.get();
        var out = new HashSet<Integer>();
        for (int i = 0; i < candidates.size(); i++) {
            var matches = store.semanticNeighbors(agentKey, candidates.get(i).text(),
                    candidates.get(i).retrievalKey(), limit, minCosine, scope, filter);
            if (matches.isEmpty()) continue;
            out.add(i);
            if (mayCorroborate && corroborated.add(matches.getFirst())) {
                Tx.run(() -> Memory.corroborate(matches.getFirst()));
            }
            EventLogger.info(EVENT_CATEGORY, agentName, null,
                    "Memory candidate dropped as a semantic duplicate of %s: \"%s\""
                            .formatted(matches, snippet(candidates.get(i).text())));
        }
        return out;
    }

    public static final String SHORTLIST_CONTAINMENT_KEY = "memory.consolidation.shortlist.minContainment";

    // Measured on a 1,038-memory store (2026-10-30): the operator's name, in 93% of rows, let the containment rule
    // admit 12.5 unrelated rows per new memory at 0.3; leaving out words in over 10% of rows cut that to 1.3.
    private static final double COMMON_WORD_SHARE = 0.10;
    // Below this many recent rows, 10% is one or two memories, and a word they share is a subject, not filler.
    private static final int COMMON_WORD_MIN_ROWS = 20;

    /**
     * Plan phase (in Tx): build the comparison pool, drop candidates that already
     * have a near-duplicate stored ({@link MemorySimilarity} NOOP), cap at
     * {@code maxPerTurn}, and collect the consolidation shortlist for the judge.
     * Superseded rows are excluded from both legs of the pool, so a superseded old
     * fact can never NOOP a re-emerging new one.
     *
     * <p>The pool is the agent's recency slice <em>plus</em> a per-candidate
     * retrieval neighborhood (JCLAW-920). The slice alone bounded dedup to the
     * newest {@code dedupScan} rows, so a fact restated after the window had moved
     * on was compared against nothing and stored again — two byte-identical pairs
     * survived that way in a 1248-row store, 1312 and 5214 ids apart. Retrieval
     * reaches the whole index, making the pool relevance-selected rather than
     * recency-selected at a cost that does not grow with the store.
     *
     * <p>Retrieval here is the keyword leg only ({@link Memory#searchByTextScored}
     * — Lucene FTS or the DB LIKE fallback). Deliberate: {@code MemoryStore.search}
     * would embed the query, and this method runs inside the plan transaction where
     * a blocking HTTP call must never happen.
     *
     * <p>Both legs keep to {@code scope} (JF-147), so a turn's candidates meet only the rows it may
     * dedup against or supersede.
     */
    private static ConsolidationPlan plan(String agentKey, List<Candidate> candidates,
                                          int maxPerTurn, double dupThreshold, int dedupScan,
                                          Set<Integer> semanticDupes, Set<Long> corroborated,
                                          boolean mayCorroborate, MemoryScope scope, IdFilter filter) {
        double shortlistMin = ConfigService.getDouble("memory.consolidation.shortlist.minJaccard", 0.2);
        // GH-15: a short addendum shares little of a long routine's wording, so Jaccard alone never
        // pairs them; this is the share of the candidate's content words the row also holds.
        double shortlistContainment = ConfigService.getDouble(SHORTLIST_CONTAINMENT_KEY, 0.3);
        int shortlistCap = ConfigService.getInt("memory.consolidation.shortlist.maxPerCandidate", 5);
        // 0.82, not 0.85: swept against a 1248-row store, 0.82 catches 10 restatement
        // pairs with no false positive, 0.85 catches 8. Below 0.80 unrelated facts
        // sharing a sentence template start matching (two different hosted apps, two
        // different providers), so this is the floor, not a tuning knob to lower.
        //
        // Re-swept for JCLAW-1054 when MemorySimilarity moved onto the search analyzer's
        // normalization, because changing tokenization redefines what these numbers measure.
        // They hold: over 792 real memory texts the stemmed rule at the SAME 0.85/0.82 finds
        // 29 restatement pairs the old one missed and drops 8, about half of which were false
        // positives (it had been collapsing two printers at different IP addresses into one).
        // Raising them to compensate would only give the misses back.
        double containment = ConfigService.getDouble("memory.autocapture.dedup.containmentThreshold", 0.82);
        double minLengthRatio = ConfigService.getDouble("memory.autocapture.dedup.minLengthRatio", 0.5);
        int retrievalLimit = ConfigService.getInt("memory.autocapture.dedup.retrievalLimit", 25);

        var recent = Memory.findByAgent(agentKey, dedupScan, scope);
        // From the recent rows alone: the pool's search hits are chosen by the candidate's own words.
        var common = commonWords(recent);
        var poolRows = consolidationPool(agentKey, candidates, recent, retrievalLimit, scope, filter);
        var poolTokens = poolRows.stream().map(m -> MemorySimilarity.Tokens.of(m.text)).toList();

        var survivors = new ArrayList<Candidate>();
        var survivorTokens = new ArrayList<MemorySimilarity.Tokens>();
        var shortlist = new ArrayList<Existing>();
        var shortlisted = new HashSet<Long>();
        int overflow = 0;
        for (int idx = 0; idx < candidates.size(); idx++) {
            if (survivors.size() >= maxPerTurn) {
                overflow = candidates.size() - idx;
                break;
            }
            if (semanticDupes.contains(idx)) continue;
            var c = candidates.get(idx);
            var toks = MemorySimilarity.Tokens.of(c.text());
            int poolMatch = duplicateIndex(toks, poolTokens, dupThreshold, containment, minLengthRatio);
            if (poolMatch >= 0) {
                var matchedId = poolRows.get(poolMatch).id;
                if (mayCorroborate && corroborated.add(matchedId)) Memory.corroborate(matchedId);
                continue;
            }
            // A within-turn duplicate restates nothing stored, so it corroborates nothing.
            if (duplicateIndex(toks, survivorTokens, dupThreshold, containment, minLengthRatio) >= 0) continue;
            survivors.add(c);
            survivorTokens.add(toks);
            int added = 0;
            for (int r : related(toks, poolTokens, common, shortlistMin, shortlistContainment, dupThreshold)) {
                if (added >= shortlistCap) break;
                var row = poolRows.get(r);
                if (shortlisted.add(row.id)) {
                    shortlist.add(new Existing(row.id, row.text));
                    added++;
                }
            }
        }
        return new ConsolidationPlan(survivors, shortlist, overflow);
    }

    /** The recent rows, then each candidate's search hits, without repeats. */
    private static List<Memory> consolidationPool(String agentKey, List<Candidate> candidates, List<Memory> recent,
                                                  int retrievalLimit, MemoryScope scope, IdFilter filter) {
        var pool = recent.stream()
                .collect(Collectors.toMap(m -> m.id, Function.identity(), (_, last) -> last, LinkedHashMap::new));
        for (var c : candidates) {
            for (var hit : Memory.searchByTextScored(agentKey, c.text(), retrievalLimit, scope, filter)) {
                pool.putIfAbsent(hit.memory().id, hit.memory());
            }
        }
        return List.copyOf(pool.values());
    }

    /**
     * Pool rows on the candidate's subject: moderate overlap below the dup threshold (at or above it the candidate
     * would have been NOOPed as a duplicate). Closest first, so a row covering much of the candidate is not capped
     * out by newer weak matches; ties keep pool order.
     */
    private static List<Integer> related(MemorySimilarity.Tokens toks, List<MemorySimilarity.Tokens> poolTokens,
                                         Set<String> common, double minJaccard, double minShare, double dupThreshold) {
        var related = new ArrayList<Map.Entry<Integer, Double>>();
        IntStream.range(0, poolTokens.size()).forEach(i -> {
            double j = jaccard(toks.raw(), poolTokens.get(i).raw());
            double share = candidateShare(toks.content(), poolTokens.get(i).content(), common);
            if ((j >= minJaccard || share >= minShare) && j < dupThreshold) {
                related.add(Map.entry(i, Math.max(j, share)));
            }
        });
        related.sort(Map.Entry.<Integer, Double>comparingByValue().reversed());
        return related.stream().map(Map.Entry::getKey).toList();
    }

    /** Index of the first entry in {@code against} that {@code toks} duplicates, or -1. */
    private static int duplicateIndex(MemorySimilarity.Tokens toks,
            List<MemorySimilarity.Tokens> against, double jaccardThreshold,
            double containmentThreshold, double minLengthRatio) {
        for (int i = 0; i < against.size(); i++) {
            if (MemorySimilarity.isDuplicate(toks, against.get(i), jaccardThreshold,
                    containmentThreshold, minLengthRatio)) return i;
        }
        return -1;
    }

    /**
     * {@code |candidate ∩ row| / |candidate|} over the candidate's words outside {@code common}. Not
     * {@link MemorySimilarity#containment}: its smaller-set denominator scores a two-word row sharing one word at 0.5 (GH-15).
     */
    private static double candidateShare(Set<String> candidate, Set<String> row, Set<String> common) {
        int counted = 0;
        int shared = 0;
        for (var t : candidate) {
            if (common.contains(t)) continue;
            counted++;
            if (row.contains(t)) shared++;
        }
        return counted == 0 ? 0 : (double) shared / counted;
    }

    /** Content words in more than {@link #COMMON_WORD_SHARE} of {@code rows}, such as the operator's name; none for a small store. */
    private static Set<String> commonWords(List<Memory> rows) {
        if (rows.size() < COMMON_WORD_MIN_ROWS) return Set.of();
        var counts = new HashMap<String, Integer>();
        for (var m : rows) for (var t : MemorySimilarity.contentTokens(m.text)) counts.merge(t, 1, Integer::sum);
        var common = new HashSet<String>();
        counts.forEach((t, n) -> {
            if (n > COMMON_WORD_SHARE * rows.size()) common.add(t);
        });
        return common;
    }

    /**
     * Judge phase (no Tx): one batched LLM call pairing the survivors against
     * the shortlist. Fail-open — a missing consolidator, disabled config, open
     * breaker, call failure, or malformed output all yield no supersessions and
     * no extensions, and the capture stores append-only, exactly the pre-525 behavior.
     */
    private static Judgment judge(String agentName, ConsolidationPlan plan,
                                   @Nullable Consolidator consolidator, CircuitBreaker breaker) {
        if (consolidator == null || plan.survivors().isEmpty() || plan.shortlist().isEmpty()) return Judgment.NONE;
        if (!ConfigService.getBoolean("memory.consolidation.enabled", true)) return Judgment.NONE;
        if (!breaker.allowRequest()) {
            EventLogger.warn(EVENT_CATEGORY, agentName, null,
                    "Memory consolidation suspended (circuit breaker %s)".formatted(breaker.state()));
            return Judgment.NONE;
        }
        try {
            var messages = List.<ChatMessage>of(
                    ChatMessage.system(CONSOLIDATION_INSTRUCTIONS),
                    ChatMessage.user(renderConsolidation(plan)));
            var raw = consolidator.judge(messages);
            breaker.recordSuccess();
            int newCount = plan.survivors().size();
            int existingCount = plan.shortlist().size();
            return new Judgment(parseSupersessions(raw, newCount, existingCount),
                    parseExtensions(raw, newCount, existingCount));
        } catch (Exception e) {
            breaker.recordFailure();
            EventLogger.warn(EVENT_CATEGORY, agentName, null,
                    "Memory consolidation judge failed (storing without supersession): %s"
                            .formatted(e.getMessage()));
            return Judgment.NONE;
        }
    }

    /**
     * Apply phase (in Tx): store the survivors, then mark judged rows
     * superseded. Survivor rows are persisted via {@link MemoryStore#storeDeferred}
     * — their vector embeddings are written by a separate post-commit pass
     * ({@link #embedStored}), never inside this write tx — and the method returns
     * the new row ids in survivor order for that pass. The judge only nominates
     * same-subject pairs; the direction is enforced here deterministically — a row
     * is superseded only when its id (serial) is strictly lower than the new row's,
     * i.e. the newer write always wins and the LLM can never flip recency
     * (JCLAW-525 AC). Each supersession is event-logged. Extensions are linked after every
     * supersession has applied, so a link lands on the routine's current row (GH-15).
     */
    private static List<String> applyPlan(String agentKey, String agentName, ConsolidationPlan plan,
                                          Judgment judgment, MemoryProvenance provenance) {
        var supersessions = judgment.supersessions();
        var store = MemoryStoreFactory.get();
        var storedIds = new ArrayList<String>(plan.survivors().size());
        var applied = new HashSet<List<Integer>>();
        for (int i = 0; i < plan.survivors().size(); i++) {
            var c = plan.survivors().get(i);
            var newIdStr = store.storeDeferred(agentKey, c.text(), c.category(), c.importance(),
                    c.retrievalKey(), provenance);
            storedIds.add(newIdStr);
            var olds = supersessions.get(i);
            if (olds == null || olds.isEmpty()) continue;
            long newId = Long.parseLong(newIdStr);
            for (int oldIdx : olds) {
                if (supersedeIfAllowed(agentName, plan.shortlist().get(oldIdx), c, newId, provenance)) {
                    applied.add(List.of(i, oldIdx));
                }
            }
        }
        for (var ext : judgment.extensions().entrySet()) {
            // A pair judged both ways is a replacement once a guard let it apply; a refused one still links.
            if (applied.contains(List.of(ext.getKey(), ext.getValue()))) continue;
            linkExtension(agentName, Long.parseLong(storedIds.get(ext.getKey())),
                    plan.shortlist().get(ext.getValue()), provenance);
        }
        return storedIds;
    }

    /** Supersedes {@code ex} by the stored candidate {@code newId} unless a guard refuses, logging the refusal. */
    private static boolean supersedeIfAllowed(String agentName, Existing ex, Candidate c, long newId,
                                              MemoryProvenance provenance) {
        if (ex.id() >= newId) return false;   // serial guard: of two facts, the newer wins
        if (!atLeastAsInformative(ex.text(), c.text())) {
            EventLogger.info(EVENT_CATEGORY, agentName, null,
                    ("Kept memory %d instead of superseding it with %d — the newer text drops "
                            + "content: \"%s\" vs \"%s\"")
                            .formatted(ex.id(), newId, snippet(c.text()), snippet(ex.text())));
            return false;
        }
        if (!sharesSubject(ex.text(), c.text())) {
            EventLogger.info(EVENT_CATEGORY, agentName, null,
                    ("Kept memory %d instead of superseding it with %d — no shared subject: "
                            + "\"%s\" vs \"%s\"")
                            .formatted(ex.id(), newId, snippet(c.text()), snippet(ex.text())));
            return false;
        }
        if (!preservesValues(ex.text(), c.text())) {
            EventLogger.info(EVENT_CATEGORY, agentName, null,
                    ("Kept memory %d instead of superseding it with %d — the newer text pins "
                            + "no %s: \"%s\" vs \"%s\"")
                            .formatted(ex.id(), newId, lostValueKinds(ex.text(), c.text()),
                                    snippet(c.text()), snippet(ex.text())));
            return false;
        }
        Memory old = Memory.findById(ex.id());
        if (old == null || old.supersededAt != null) return false;
        if (guestOverNonGuest(provenance, old)) {
            EventLogger.info(EVENT_CATEGORY, agentName, null,
                    ("Kept memory %d instead of superseding it with %d — a guest's turn never "
                            + "replaces a memory that is not a guest's").formatted(ex.id(), newId));
            return false;
        }
        old.supersede(newId);
        EventLogger.info(EVENT_CATEGORY, agentName, null,
                "Memory %d superseded by %d: \"%s\" → \"%s\""
                        .formatted(ex.id(), newId, snippet(ex.text()), snippet(c.text())));
        return true;
    }

    /** Record {@code newId} as extending {@code target}'s live head, under supersession's serial and guest guards. */
    private static void linkExtension(String agentName, long newId, Existing target, MemoryProvenance provenance) {
        Memory added = Memory.findById(newId);
        if (added == null) return;
        Memory head = liveHead(target.id());
        if (head == null || !head.agent.id.equals(added.agent.id)) {
            EventLogger.info(EVENT_CATEGORY, agentName, null,
                    "Kept memory %d unlinked from %d — that memory has no current version"
                            .formatted(newId, target.id()));
            return;
        }
        if (head.id >= newId) {
            EventLogger.info(EVENT_CATEGORY, agentName, null,
                    "Kept memory %d unlinked from %d — a memory only extends an older one"
                            .formatted(newId, head.id));
            return;
        }
        if (guestOverNonGuest(provenance, head)) {
            EventLogger.info(EVENT_CATEGORY, agentName, null,
                    ("Kept memory %d unlinked from %d — a guest's turn never extends a memory that is "
                            + "not a guest's").formatted(newId, head.id));
            return;
        }
        added.extendsId = head.id;
        added.save();
        EventLogger.info(EVENT_CATEGORY, agentName, null,
                "Memory %d linked as an extension of %d: \"%s\" extends \"%s\""
                        .formatted(newId, head.id, snippet(added.text), snippet(head.text)));
    }

    /** {@code id}'s row, or the live row that superseded it, followed at most {@link #MAX_HEAD_HOPS} times. */
    private static @Nullable Memory liveHead(Long id) {
        Memory row = Memory.findById(id);
        for (int hop = 0; row != null && row.supersededAt != null; hop++) {
            if (hop == MAX_HEAD_HOPS || row.supersededById == null) return null;
            row = Memory.findById(row.supersededById);
        }
        return row;
    }

    /** A guest's view includes the operator's rows; the guest may restate one but never retire it (JF-147). */
    private static boolean guestOverNonGuest(MemoryProvenance provenance, Memory old) {
        return provenance.authorType() == MemoryAuthorType.GUEST_TURN && old.authorType != MemoryAuthorType.GUEST_TURN;
    }

    /**
     * Post-commit embedding pass (JCLAW-807-follow-up): runs after {@link #applyPlan}'s
     * write tx has committed, so the (up to {@code maxPerTurn}) blocking embedding
     * calls never pin that tx's pooled connection. Each row's embedding is generated
     * and written by the store outside the write tx (a fresh short tx for the pgvector
     * UPDATE, or a no-DB Lucene upsert); a no-op when vector memory is disabled.
     */
    private static int embedStored(List<String> storedIds) {
        if (storedIds.isEmpty()) return 0;
        var store = MemoryStoreFactory.get();
        int embedded = 0;
        for (var id : storedIds) {
            try {
                store.embedStored(id);
                embedded++;
            } catch (Exception e) {
                // JCLAW-1015: JpaMemoryStore.embedStored swallows provider and Lucene failures
                // internally, but not a throw from its own snapshot transaction — a pool timeout
                // on one id abandoned every id after it. Those rows are already committed and
                // FTS-searchable; what they lose is the vector leg, and nothing re-embeds them
                // because MemoryReembedService reads a marker this path never touches.
                EventLogger.warn(EVENT_CATEGORY, null, null,
                        "Memory %s stored but not embedded: %s".formatted(id, e.getMessage()));
            }
        }
        return embedded;
    }

    /**
     * How much of the superseded row's content a survivor must carry to replace it
     * (JCLAW-1050). Measured on the shapes consolidation actually pairs: narrower
     * restatements land at 0.375-0.500 ("osteopath is called Ines and her clinic is on Rua
     * do Almada" → "osteopath is named Ines"), genuine corrections at 1.0 or above ("lives
     * in Porto" → "lives in Lisbon"; "flight is at 08:00" → "at 11:30 from Gate 4"). The
     * sweep is clean anywhere in 0.55-1.00 and breaks at 0.50; 0.75 centers that gap.
     */
    private static final double SUPERSEDE_MIN_CONTENT_RATIO = 0.75;

    /**
     * Whether {@code replacement} may supersede {@code existing}, by content volume.
     *
     * <p>Recency decides between two facts that disagree — that is the JCLAW-525 rule and it
     * stays. It is the wrong rule for a candidate that merely restates an existing memory
     * with less in it: UAT watched a clinic address vanish because the extractor re-emitted
     * a thinner version of a fact already stored, and the serial guard let it win.
     *
     * <p>Refusing costs a redundant row that both remain visible and recallable; allowing
     * costs content with nothing to recover it from. A stale row an operator can see beats
     * a detail they cannot.
     */
    private static boolean atLeastAsInformative(String existing, String replacement) {
        int older = MemorySimilarity.contentTokens(existing).size();
        if (older == 0) return true;
        int newer = MemorySimilarity.contentTokens(replacement).size();
        return newer >= SUPERSEDE_MIN_CONTENT_RATIO * older;
    }

    /** Tokens that only ever qualify a number, so sharing one is not sharing a subject. */
    private static final Set<String> VALUE_MARKERS = Set.of("am", "pm");

    /**
     * Whether the two texts are about the same thing at all, by shared non-numeric content
     * (JCLAW-942).
     *
     * <p>{@link #atLeastAsInformative} asks only how <em>much</em> content the replacement
     * has, never whether it concerns the same subject, so any sufficiently long memory could
     * retire any other the judge happened to pair. Measured over a 302-turn LongMemEval
     * ingest: of 104 supersessions, 11% shared no non-numeric token with what they retired —
     * "Emma taught the user how to make a Negroni" replaced by "the user is interested in
     * infusing spirits with lavender", and a memory about gym sessions at 7:00 pm retired by
     * one about stopping work email at 7 pm. The prompt already forbids pairing
     * related-but-different facts; the judge does it anyway.
     *
     * <p>Numbers and clock markers are excluded from the evidence precisely because they are
     * what those false pairs shared. A shared time is not a shared subject, and "pm" carries
     * no more subject information than the "7" it qualifies — excluding the digits alone
     * left the gym/work-email pair still sharing {@code pm} and still passing.
     *
     * <p>Deliberately weak — one shared noun is enough. A correction keeps its subject while
     * changing its value ("lives in Porto" → "lives in Lisbon"), so anything stricter starts
     * refusing the updates supersession exists to apply. This blocks only pairs with no
     * lexical claim to being about the same thing, and the cost of a false refusal is a
     * redundant row that both remain visible and recallable.
     */
    private static boolean sharesSubject(String existing, String replacement) {
        var shared = MemorySimilarity.contentTokens(existing);
        shared.retainAll(MemorySimilarity.contentTokens(replacement));
        return shared.stream().anyMatch(t ->
                !VALUE_MARKERS.contains(t) && !t.chars().allMatch(Character::isDigit));
    }

    /**
     * Whether {@code replacement} still pins every kind of value {@code existing} did
     * (JCLAW-942).
     *
     * <p>Neither guard above can see this. {@link #atLeastAsInformative} counts tokens
     * without asking which, and {@link #sharesSubject} deliberately ignores numbers when
     * looking for a shared subject — so a replacement can be long enough and about the same
     * thing while dropping the one detail that made the old row worth keeping. Measured over
     * a 302-turn LongMemEval ingest: of 104 supersessions, 16 retired a memory carrying a
     * date, time, duration or quantity and 15 of those dropped it. "on page 250 of 'The
     * Nightingale'" was retired by "currently reading 'Sapiens'"; "a daily tidying routine
     * for 3 weeks" by "has made a significant positive difference".
     *
     * <p>Compares kinds rather than values, because a correction refills the slot it
     * empties — "flight is at 08:00" → "at 11:30 from Gate 4" keeps a clock and must still
     * pass, and that pair is the worked example in {@link #SUPERSEDE_MIN_CONTENT_RATIO}'s
     * note. Only a kind vanishing outright is destruction. It follows that two distinct
     * events of the same shape are still not separated — "caught 7 bass on 7/10" may retire
     * "caught 9 bass on 7/22" — which stays a judge problem, as 08454ef4 recorded.
     */
    private static boolean preservesValues(String existing, String replacement) {
        return TemporalExpressions.valueKinds(replacement).containsAll(TemporalExpressions.valueKinds(existing));
    }

    /** The kinds in the event log line, so an operator sees what the refusal protected. */
    private static String lostValueKinds(String existing, String replacement) {
        var lost = TemporalExpressions.valueKinds(existing);
        lost.removeAll(TemporalExpressions.valueKinds(replacement));
        return String.join("/", lost);
    }

    private static String snippet(String text) {
        return text.length() <= 60 ? text : text.substring(0, 57) + "...";
    }

    // ─── Parsing & helpers ───────────────────────────────────────────────────

    /**
     * Parse the extractor's raw output into candidates, from the reply's last
     * {@code {"memories":[...]}} object or its last bare array ({@link ReplyJson}); returns an
     * empty list on any malformed/non-JSON output (capture nothing this turn). A reply cut off
     * inside its array of rows keeps the complete ones, and one warning says so. A malformed row
     * is dropped alone, and one warning counts them.
     */
    public static List<Candidate> parseCandidates(@Nullable String raw) {
        return parseCandidates(null, raw);
    }

    private static List<Candidate> parseCandidates(@Nullable String agentName, @Nullable String raw) {
        var out = new ArrayList<Candidate>();
        if (raw == null || raw.isBlank()) return out;
        try {
            var rows = memoriesOfLastObject(raw);
            boolean cutOff = false;
            if (rows == null) {
                rows = ReplyJson.cutOffRows(raw, KEY_MEMORIES).orElse(null);
                cutOff = rows != null;
            }
            // After the cut-off list: a draft before it, or objects its half-written row holds, are no rows.
            if (rows == null) rows = lastBareRows(raw);
            if (rows == null) return out;
            var faults = new ArrayList<String>();
            for (var el : rows) {
                var fault = addCandidate(el, out);
                if (fault != null) faults.add(fault);
            }
            if (!faults.isEmpty()) {
                EventLogger.warn(EVENT_CATEGORY, agentName, null, "Dropped %d malformed extractor row(s) (%s)"
                        .formatted(faults.size(), String.join(", ", new TreeSet<>(faults))));
            }
            if (cutOff) {
                EventLogger.warn(EVENT_CATEGORY, agentName, null, ("The extractor's reply ends inside its list of "
                        + "memories: kept its %d complete row(s). memory.autocapture.maxTokens cuts off a longer reply.")
                        .formatted(out.size()));
            }
        } catch (Exception _) {
            return new ArrayList<>();
        }
        return out;
    }

    /**
     * Adds the row's candidate, if its text says anything. Returns the kind of fault when the row had to be
     * dropped, never what it says: that is the user's conversation, and the kind is logged.
     */
    private static @Nullable String addCandidate(JsonElement row, List<Candidate> out) {
        // Gson reads the trailing comma of [a,] as a null row.
        if (row.isJsonNull()) return null;
        if (!row.isJsonObject()) return "not an object";
        var o = row.getAsJsonObject();
        if (!o.has(KEY_TEXT)) return "no text";
        try {
            var candidate = parseCandidate(o);
            if (candidate != null) out.add(candidate);
            return null;
        } catch (RuntimeException _) {
            return "unreadable";
        }
    }

    /** The top-level {@code ownerName} of the extractor's reply, or null when it gives none. */
    static @Nullable String parseOwnerName(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            var object = ReplyJson.lenientObject(raw).orElse(null);
            if (object == null || !object.has(KEY_OWNER_NAME) || !object.get(KEY_OWNER_NAME).isJsonPrimitive()) return null;
            var name = object.get(KEY_OWNER_NAME).getAsString().strip();
            return name.isEmpty() ? null : name;
        } catch (RuntimeException _) {
            return null;
        }
    }

    private static @Nullable JsonArray memoriesOfLastObject(String raw) {
        var object = ReplyJson.lenientObject(raw).orElse(null);
        if (object == null || !object.has(KEY_MEMORIES) || !object.get(KEY_MEMORIES).isJsonArray()) return null;
        return object.getAsJsonArray(KEY_MEMORIES);
    }

    /** The last bare array, if it holds an object: one that holds none is a footnote. */
    private static @Nullable JsonArray lastBareRows(String raw) {
        return ReplyJson.lenientArray(raw)
                .filter(rows -> rows.asList().stream().anyMatch(JsonElement::isJsonObject)).orElse(null);
    }

    /** {@code el} as gson reads it into text, a one-element array as its element included; null for any other shape. */
    private static @Nullable String textOrNull(JsonElement el) {
        try {
            return el.getAsString();
        } catch (IllegalStateException | UnsupportedOperationException _) {
            return null;
        }
    }

    /** One extractor row as a {@link Candidate}, or null when its text is null or blank. Throws when it is no text at all. */
    private static @Nullable Candidate parseCandidate(JsonObject o) {
        if (o.get(KEY_TEXT).isJsonNull()) return null;
        var text = o.get(KEY_TEXT).getAsString().strip();
        if (text.isEmpty()) return null;
        // JCLAW-927: the prompt names five categories and says to pick exactly one;
        // the model still returns others (opinion, belief, instruction, project).
        // Storing those verbatim leaves rows the taxonomy does not describe, and
        // silently drops them to BASELINE_IMPORTANCE whenever the extractor also
        // omits importance.
        var rawCategory = o.has(KEY_CATEGORY) ? MemoryCategory.normalize(textOrNull(o.get(KEY_CATEGORY))) : null;
        // JCLAW-981: coerceForCapture, not coerceForStorage — capture may not assign
        // core. That tier is granted by an explicit operator instruction only.
        var category = MemoryCategory.coerceForCapture(rawCategory);
        if (rawCategory != null && !rawCategory.equals(category)) {
            EventLogger.warn(EVENT_CATEGORY,
                    "Extractor returned category '%s', which capture may not assign; stored as '%s'"
                            .formatted(rawCategory, category));
        }
        double importance = (o.has(KEY_IMPORTANCE) && !o.get(KEY_IMPORTANCE).isJsonNull())
                ? clamp01(safeDouble(o.get(KEY_IMPORTANCE)))
                : MemoryCategory.defaultImportanceFor(category);
        // JCLAW-529: identity facts go to the always-loaded tier instead of competing
        // for vector-search slots. The importance lift is not cosmetic — findCore
        // filters on memory.coreload.minImportance (0.8), and the extractor scores
        // facts like "the user's son X was born on Y" at 0.7, so a promotion without
        // it would admit the memory to a tier that then never renders it.
        if (MemoryIdentityClass.isIdentity(text)) {
            category = MemoryCategory.CORE.label;
            importance = Math.max(importance, MemoryCategory.defaultImportanceFor(category));
        }
        return new Candidate(text, category, importance, parseQuestions(o));
    }

    /** Cap on stored questions: the prompt asks for two or three, this bounds a model that ignores that. */
    private static final int MAX_QUESTIONS = 5;

    /**
     * The {@code questions} array as one newline-joined block, or null when the model
     * omitted it (JCLAW-529). Absent is the pre-529 behavior, not an error — the row
     * simply embeds its statement alone.
     */
    private static @Nullable String parseQuestions(JsonObject o) {
        if (!o.has(KEY_QUESTIONS) || !o.get(KEY_QUESTIONS).isJsonArray()) return null;
        var joined = new StringBuilder();
        for (var q : o.getAsJsonArray(KEY_QUESTIONS)) {
            if (q == null || !q.isJsonPrimitive()) continue;
            var s = q.getAsString().strip();
            if (s.isEmpty()) continue;
            if (!joined.isEmpty()) joined.append('\n');
            joined.append(s);
            if (joined.chars().filter(ch -> ch == '\n').count() + 1 >= MAX_QUESTIONS) break;
        }
        return joined.isEmpty() ? null : joined.toString();
    }

    /**
     * Parse the consolidation judge's output into {@code survivor index →
     * superseded shortlist indices} (JCLAW-525), from the reply's last JSON object;
     * out-of-range and duplicate indices are dropped, a malformed entry is
     * dropped alone, and a reply that holds no such list yields no
     * supersessions (fail-open, the capture stores append-only).
     * Public because the test tree compiles into the default package.
     */
    public static Map<Integer, List<Integer>> parseSupersessions(@Nullable String raw, int newCount, int existingCount) {
        if (raw == null || raw.isBlank()) return Map.of();
        var out = new LinkedHashMap<Integer, List<Integer>>();
        try {
            var root = ReplyJson.lenientObject(raw).orElse(null);
            if (root == null || !root.has(KEY_SUPERSESSIONS) || !root.get(KEY_SUPERSESSIONS).isJsonArray()) {
                return Map.of();
            }
            for (var el : root.getAsJsonArray(KEY_SUPERSESSIONS)) {
                addSupersessionIfValid(el, newCount, existingCount, out);
            }
        } catch (Exception _) {
            return Map.of();
        }
        return out;
    }

    /**
     * Validate one judge entry and record it. Guards mirror the JCLAW-525
     * contract: non-object entries, missing/mis-typed fields, and
     * out-of-range indices are dropped; duplicate old-indices collapse. An
     * index that is no number drops the whole entry.
     */
    private static void addSupersessionIfValid(JsonElement el, int newCount, int existingCount,
            Map<Integer, List<Integer>> out) {
        if (!el.isJsonObject()) return;
        var o = el.getAsJsonObject();
        if (!o.has(KEY_NEW) || !o.has(KEY_OLD) || !o.get(KEY_OLD).isJsonArray()) return;
        int newIdx;
        var olds = new ArrayList<Integer>();
        try {
            newIdx = o.get(KEY_NEW).getAsInt();
            for (var oldEl : o.getAsJsonArray(KEY_OLD)) {
                int oldIdx = oldEl.getAsInt();
                if (oldIdx >= 0 && oldIdx < existingCount && !olds.contains(oldIdx)) {
                    olds.add(oldIdx);
                }
            }
        } catch (IllegalStateException | NumberFormatException | UnsupportedOperationException _) {
            return;
        }
        if (newIdx >= 0 && newIdx < newCount && !olds.isEmpty()) out.merge(newIdx, olds, (a, _) -> a);
    }

    /**
     * Parse the judge's {@code extensions} into {@code survivor index → extended shortlist index}
     * (GH-15), keeping the first entry for each survivor. Both indices must be whole JSON numbers
     * in range; any other entry is dropped alone, and output with no {@code extensions} array
     * yields no links. Public because the test tree compiles into the default package.
     */
    public static Map<Integer, Integer> parseExtensions(@Nullable String raw, int newCount, int existingCount) {
        if (raw == null || raw.isBlank()) return Map.of();
        var out = new LinkedHashMap<Integer, Integer>();
        try {
            var root = ReplyJson.lenientObject(raw).orElse(null);
            if (root == null || !root.has(KEY_EXTENSIONS) || !root.get(KEY_EXTENSIONS).isJsonArray()) {
                return Map.of();
            }
            for (var el : root.getAsJsonArray(KEY_EXTENSIONS)) {
                addExtensionIfValid(el, newCount, existingCount, out);
            }
        } catch (Exception _) {
            return Map.of();
        }
        return out;
    }

    private static void addExtensionIfValid(JsonElement el, int newCount, int existingCount,
                                            Map<Integer, Integer> out) {
        if (!el.isJsonObject()) return;
        var o = el.getAsJsonObject();
        if (!o.has(KEY_NEW) || !o.has(KEY_EXTENDS)) return;
        var newEl = o.get(KEY_NEW);
        var extEl = o.get(KEY_EXTENDS);
        if (!isInt(newEl) || !isInt(extEl)) return;
        int newIdx = newEl.getAsInt();
        int extIdx = extEl.getAsInt();
        if (newIdx < 0 || newIdx >= newCount || extIdx < 0 || extIdx >= existingCount) return;
        out.putIfAbsent(newIdx, extIdx);
    }

    /** A JSON number with no fractional part: {@code getAsInt} would truncate 1.5 or parse "1". */
    private static boolean isInt(JsonElement el) {
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) return false;
        double d = el.getAsDouble();
        return d == Math.rint(d) && Math.abs(d) <= Integer.MAX_VALUE;
    }

    private static String renderConsolidation(ConsolidationPlan plan) {
        var sb = new StringBuilder("NEW:\n");
        IntStream.range(0, plan.survivors().size())
                .forEach(i -> sb.append(i).append(": ").append(plan.survivors().get(i).text()).append('\n'));
        sb.append("\nEXISTING:\n");
        IntStream.range(0, plan.shortlist().size())
                .forEach(i -> sb.append(i).append(": ").append(plan.shortlist().get(i).text()).append('\n'));
        return sb.toString();
    }

    private static List<Candidate> dedupeWithinBatch(List<Candidate> in) {
        var kept = new ArrayList<Candidate>();
        var keptTokens = new ArrayList<Set<String>>();
        for (var c : in) {
            var toks = tokenize(c.text());
            // Tighter threshold within a single extraction — only drop near-identical.
            if (!isDuplicate(toks, keptTokens, 0.95)) {
                kept.add(c);
                keptTokens.add(toks);
            }
        }
        return kept;
    }

    private static boolean isDuplicate(Set<String> toks, List<Set<String>> against, double threshold) {
        return against.stream().anyMatch(other -> jaccard(toks, other) >= threshold);
    }

    static Set<String> tokenize(String text) {
        return MemorySimilarity.tokenize(text);
    }

    static double jaccard(Set<String> a, Set<String> b) {
        return MemorySimilarity.jaccard(a, b);
    }

    private static double safeDouble(JsonElement el) {
        try {
            return el.getAsDouble();
        } catch (Exception _) {
            try {
                return Double.parseDouble(el.getAsString().trim());
            } catch (Exception _) {
                return MemoryCategory.BASELINE_IMPORTANCE;
            }
        }
    }

    private static double clamp01(double v) {
        if (v < 0.0) return 0.0;
        return Math.min(v, 1.0);
    }

    /**
     * Closing turn, so the request ends on a user message.
     *
     * <p>Mem0 hands its two role-tagged messages to an ingestion endpoint that
     * reformats them server-side; this extractor is a plain chat completion,
     * where a trailing assistant message is prefill on several providers — the
     * model continues that text instead of answering. Ending here keeps the
     * role separation without inviting that.
     */
    static final String EXTRACTION_REQUEST =
            "Extract now, from the user turn above only. Output the JSON object and nothing else.";

    private static CaptureResult logged(String agentName, CaptureResult r) {
        String skipSuffix = r.skipped() > 0 ? " (%d skipped)".formatted(r.skipped()) : "";
        String reason = r.skipReason() != null ? r.skipReason() : "all_duplicates";
        String msg = r.captured() > 0
                ? "Auto-captured %d memory(ies)%s".formatted(r.captured(), skipSuffix)
                : "Auto-capture stored nothing (%s)".formatted(reason);
        EventLogger.info(EVENT_CATEGORY, agentName, null, msg);
        return r;
    }

    // ─── Extraction prompt (adapted from OpenClaw / Mem0 patterns) ────────────

    static final String EXTRACTION_INSTRUCTIONS = """
            You extract durable, reusable memories from a single conversation turn so a future session can recall them. Output ONLY a JSON object — no prose, no code fences.

            You are given the turn as real messages: a user turn, then the assistant turn that answered it. Only the USER turn is a source. The assistant turn is supplied so you can resolve pronouns and references in the user's words — never extract from it, however factual, confident or authoritative it sounds. If the substance of a memory you are about to write appears only in the assistant turn, discard that memory.

            Extract a memory ONLY when the user has conveyed something that is:
            - durable (true beyond this turn — not a transient request like "summarize this"),
            - explicit (actually stated by the USER — not your inference, and not the assistant's claim), and
            - reusable (would help a future session serve this user better).

            Do NOT extract: anything the assistant said — including its confident factual claims about products, systems or capabilities, which are frequently wrong — nor speculation, one-off task instructions, pleasantries, or sensitive secrets (passwords, full card numbers, API keys).

            A preference or a decision counts only when the user states it as standing: "always", "never", "from now on", "I prefer", "whenever you", or plainly as how they want things done in general. The requirements of the task the turn asks for are never a preference or a decision, however detailed, numbered or often the same request recurs: the length, format, sections, tone, timestamps or steps a request specifies belong to that request alone. "Transcribe this video with timestamp markers every 2-3 minutes, a 300-500 word summary and 5-8 key takeaways" and "Write a 200-word post with three hashtags" give nothing.

            A lesson counts only when the turn corrects something the assistant got wrong, or says what went wrong, and what to do differently: "You deleted the wrong folder; always confirm the path first" is a lesson.

            Facts and entities the user states about themselves, their people, projects, places and systems qualify as before: "My NAS is at 192.168.0.50" is a fact to keep.

            A request or a question takes its subject for granted rather than stating it. "Forget my dentist's name" does not tell you the user has a dentist, and "what did I say about my accountant" does not tell you they have one. Extract what the user claims, never what their wording assumes.

            Write each memory as one concise, self-contained sentence in the third person ("The user ...", "The project ..."), resolving pronouns so it stands alone out of context. Preserve exact identifiers (names, paths, IDs, URLs) verbatim.

            Preserve every date, time, duration and quantity the turn gives, in the memory that carries the fact they belong to. Write "The user has been keeping a daily tidying routine since 2 September" rather than "The user has a daily tidying routine", and "The user attended the Seattle International Film Festival in June 2021 and watched 8 films" rather than "The user attended the Seattle International Film Festival and watched 8 films". "Concise" never means dropping the when or the how-many: a fact stripped of them cannot answer the question it was stored to answer, and the capture timestamp records when you wrote the memory, not when the thing happened.

            One fact per memory. If the turn states two things, emit two memories — "Mateo's nickname is Ziggy and Rafa's nickname is Bolt" is two facts, not one. State the fact directly: write "The user's daughter Nadia is allergic to peanuts", not "The user said that Nadia is allergic to peanuts".

            Splitting must not lose anything. A durable fact often arrives inside a passing remark: "my son Theo turns 12 next week" tells you the user has a son named Theo, which is worth keeping even though the birthday itself is transient. Extract the durable part rather than discarding the sentence.

            A routine or procedure the user wants carried out on request — steps they will later ask you to run — is the exception to one fact per memory: keep every step, in order, in a single memory, and say what it is for: "The user's daily morning routine, run when they ask for it: check email, review the calendar, then post the day's plan to Slack". A later turn that adds, removes or changes one step is its own memory that names the routine it belongs to: "The user wants checking the weather added to their daily morning routine, after reviewing the calendar".

            When the user's turn says how they are related to a person or thing, keep that relationship in the sentence: "The user's son Theo goes by Bo", not "Theo goes by Bo". Only when the turn actually says it — never guess a relationship it did not state.

            Also give each memory "questions": two or three short questions, phrased the way this user would later ask them, that this memory answers. Ask through the relationship where there is one ("what do my kids go by?") rather than by name, because that is how the question will arrive. These are used to find the memory later and are never shown to anyone.

            For a routine or procedure, at least one of the "questions" is the short, casual way the user will start it — "do my morning stuff", "morning routine" — because the request that triggers it arrives as a brief command that shares few words with the steps.

            Classify each into exactly one category:
            - fact: a stable factual statement
            - preference: how the user wants things done from now on, stated as standing; never one task's requirements
            - decision: a choice the user made that holds beyond this turn, and (if given) its rationale
            - entity: attributes of a specific named person, place, project, system, or account
            - lesson: what to do differently, from a turn that corrects a failure

            Assign each an importance from 0.0 to 1.0 (higher = more broadly and lastingly useful).

            Respond with exactly this shape, and an empty array when nothing qualifies:
            {"memories":[{"text":"...","category":"fact","importance":0.6,"questions":["...","..."]}]}
            """;

    // ─── Consolidation prompt (JCLAW-525, Mem0 UPDATE / Zep invalidation) ─────

    static final String CONSOLIDATION_INSTRUCTIONS = """
            You maintain an agent's long-term memory. You are given NEW memories (just captured) and EXISTING memories (already stored), each numbered from 0. Identify which EXISTING memories each NEW memory supersedes.

            A supersession replaces one fact with a newer version of THAT SAME FACT. The test is whether both texts answer the same question about the same thing, so that keeping both would leave the store contradictory or redundant. "The user lives in Porto" supersedes "The user lives in Berlin" — both answer "where does the user live". A duplicate phrased differently supersedes the older phrasing, and a correction supersedes the value it corrects.

            Two facts that merely mention the same person, place, project, tool or number are NOT a supersession, however strong the wording overlap. "The user has two sons, Mateo (18) and Rafa (12)" is not superseded by "The user is shopping for a telescope for 12-year-old Rafa": one answers who the user's children are and the other what they are shopping for, and retiring the first would lose Mateo entirely. Two printers, two hosts, two trips, two books and two events of the same kind are each separate facts.

            Most pairs you are shown overlap in wording without being the same fact. Pairing nothing is a correct and common answer. If you cannot name the single question both texts answer, do not pair them.

            For each supersession give "question": the one question both texts answer, in five words or fewer.

            A NEW memory can instead EXTEND an existing one: it adds a step, item or detail to the routine, procedure or list that the existing memory describes, so that the two together are the current whole and both stay true. "The user wants checking the weather added to their morning routine" extends "The user's morning routine is to make coffee, read the news and review the calendar". An extension never supersedes: list it under "extensions", not "supersessions". Give each NEW memory at most one extension, naming the EXISTING memory that describes the routine itself.

            Never judge which side is more recent — the NEW entries are always the newer ones.

            Output ONLY a JSON object — no prose, no code fences — with exactly this shape, and an empty array for either key when nothing qualifies:
            {"supersessions":[{"new":0,"old":[2],"question":"where does the user live"}],"extensions":[{"new":1,"extends":3}]}
            """;
}
