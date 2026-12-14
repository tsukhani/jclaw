package agents;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.opentelemetry.context.Context;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.ProviderRegistry;
import llm.ReplyJson;
import llm.routing.ModelRouter;
import memory.MemoryAutoCapture;
import models.Agent;
import models.Message;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.LoadTestRunner;
import services.SessionCompactor;
import services.Tx;
import tools.CheckListTool;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Closes the items of a checklist that the reply ending a turn finished (JF-974). The reply often does a list's last
 * items itself, and nothing updates the list after it, so marking them first costs the model a call carrying the
 * turn's whole context, which a flash model skips. After the reply, one call on the model the turn ran on reads only
 * the list and the reply and names the open items the reply finished; only those are marked completed.
 */
public final class ChecklistCloseout {

    private ChecklistCloseout() {}

    /**
     * Reply characters the call carries; a longer reply goes as its head and tail, so a call's cost stays bounded. Two
     * 37,000–41,000-character reports cut to 24,000 had their finished item marked 63 times in 72 on
     * deepseek-v4.1-flash, and sent whole 70 in 72 (JF-1023).
     */
    public static final int REPLY_CAP = 48_000;

    /**
     * Room for a reasoning model's thinking and a quote per finished item, which can be a whole section of the reply:
     * kimi-k2.6 ran past 4,096 tokens quoting nine items of a 42,000-character report (JF-1023). Quotes that do not
     * overlap stay within the {@link #REPLY_CAP} the reply is cut to, and a call is billed for what it generates.
     */
    private static final int MAX_OUTPUT = 16_384;

    private static final String CATEGORY = "checklist";

    public static final String SYSTEM_PROMPT = """
            An agent kept a checklist while it worked, and the reply below ended its turn, so nothing else will update \
            the list. Name each open item, one not marked completed, that the reply itself does in full or reports as \
            done. An item that sets a number, a length or a scope, such as five facts, four lines or every file, is \
            done only when the reply meets it, so count: a part of it is not done, however the reply presents it. A \
            summary, outline or gist of what an item asks for is not that thing. Leave out an item the reply only \
            starts, plans, puts off to a later turn or asks the operator about. For each item you name, quote the \
            words of the reply that finish it. Answer with only a JSON object: {"finished": [{"item": 3, "quote": "the \
            words that finish item 3"}]} names item 3, and {"finished": []} names none.""";

    /**
     * A close-out due: the list as stored when the turn ended and when it was stored, the reply, and the model the
     * turn ran on.
     */
    public record Request(Long conversationId, String agentName, JsonArray items, Instant storedAt, String reply,
                          String providerName, String modelId, LlmProvider.@Nullable Fallback fallback,
                          @Nullable String channelType) {}

    /** The close-out's model call: the answer's text, or null when the model gave none. */
    @FunctionalInterface
    public interface Judge {
        @Nullable String ask(List<ChatMessage> messages);
    }

    private static final Map<Long, Request> REQUESTS_FOR_TEST = new ConcurrentHashMap<>();

    /** The close-out the conversation's latest reply asked for in test mode, which runs none; null when it asked none. */
    public static @Nullable Request requestedForTest(Long conversationId) {
        return REQUESTS_FOR_TEST.get(conversationId);
    }

    /**
     * Start the close-out a committed reply calls for, if any. Call on the turn's thread before it releases the
     * conversation, inside its model binding, so the model resolved is the one that answered. Never throws.
     */
    public static void afterReply(Agent agent, @Nullable Long conversationId, String reply, boolean truncated) {
        if (conversationId == null || truncated || reply.isBlank() || !eligible(agent)) return;
        try {
            var request = Tx.run(() -> request(agent, conversationId, reply));
            if (request == null) return;
            if (Play.runningInTestMode()) {
                REQUESTS_FOR_TEST.put(conversationId, request);
                return;
            }
            Thread.ofVirtual().name("checklist-closeout").start(Context.current().wrap(() -> run(request)));
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, agent.name, null, "Checklist close-out not started: %s".formatted(e.getMessage()));
        }
    }

    /** A subagent's list is not the operator's to watch, and a load test's turns are traffic under measurement. */
    public static boolean eligible(Agent agent) {
        return !agent.isSubagent()
                && !LoadTestRunner.LOADTEST_AGENT_NAME.equals(agent.name)
                && !LoadTestRunner.LOADTEST_TOOLS_AGENT_NAME.equals(agent.name);
    }

    /**
     * The close-out due for the conversation's list, or null when none is: no list, none of it open, or a list last
     * stored before the operator's newest message, which an earlier request set. Must run inside a transaction.
     */
    public static @Nullable Request request(Agent agent, Long conversationId, String reply) {
        var conversation = ConversationService.findById(conversationId);
        if (conversation == null || conversation.checklistUpdatedAt == null) return null;
        var items = CheckListTool.storedItems(conversation.checklist);
        if (items == null || !CheckListTool.hasOpenItem(items)) return null;
        var asked = latestOperatorMessageAt(conversationId);
        if (asked != null && !conversation.checklistUpdatedAt.isAfter(asked)) return null;
        var providerName = ModelResolver.effectiveModelProvider(agent, conversation);
        var modelId = ModelResolver.effectiveModelId(agent, conversation);
        if (providerName == null || modelId == null) return null;
        return new Request(conversationId, agent.name, items, conversation.checklistUpdatedAt, reply, providerName,
                modelId, ModelResolver.fallbackFor(agent, conversation), conversation.channelType);
    }

    // A subagent's result and a background notice are user rows too, tagged with a kind; a steered request has a kind
    // and joins the turn it was steered into. Only a message the operator sent starts a request.
    private static @Nullable Instant latestOperatorMessageAt(Long conversationId) {
        return Message.find("SELECT MAX(m.createdAt) FROM Message m WHERE m.conversation.id = ?1 AND m.role = ?2"
                        + " AND m.messageKind IS NULL AND m.subagentRunId IS NULL",
                conversationId, MessageRole.USER.value).first();
    }

    /** {@link #MAX_OUTPUT}, lowered to the model's configured output limit, which a turn's own call keeps to. */
    public static int maxOutput(String providerName, String modelId) {
        return ModelRouter.findModel(providerName, modelId)
                .map(ModelInfo::maxTokens)
                .filter(limit -> limit > 0)
                .map(limit -> Math.min(limit, MAX_OUTPUT))
                .orElse(MAX_OUTPUT);
    }

    /** Ask the request's model which open items the reply finished, and close those. Never throws. */
    public static void run(Request request) {
        try {
            var provider = ProviderRegistry.get(request.providerName());
            if (provider == null) {
                EventLogger.warn(CATEGORY, request.agentName(), request.channelType(),
                        "Checklist close-out skipped: provider %s is not configured".formatted(request.providerName()));
                return;
            }
            if (MemoryAutoCapture.providerIsProbing(provider)) {
                EventLogger.info(CATEGORY, request.agentName(), request.channelType(),
                        "Checklist close-out skipped: provider %s is probing its circuit breaker"
                                .formatted(request.providerName()));
                return;
            }
            int limit = maxOutput(request.providerName(), request.modelId());
            var response = LlmProvider.chatWithFailover(provider, request.fallback(), request.modelId(),
                    messages(request.items(), request.reply()), List.of(), limit, null, request.channelType());
            var cutOff = !response.choices().isEmpty()
                    && TruncationDiagnostics.isTruncationFinish(response.choices().getFirst().finishReason());
            apply(request, SessionCompactor.firstChoiceText(response), cutOff ? limit : null);
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, request.agentName(), request.channelType(),
                    "Checklist close-out failed: %s".formatted(e.getMessage()));
        }
    }

    /**
     * Ask {@code judge} which open items the reply finished, mark those completed and hand the open views the list.
     * Returns the list stored, or null when the answer named none or a later list was stored meanwhile.
     */
    public static @Nullable JsonArray closeOut(Request request, Judge judge) {
        return apply(request, judge.ask(messages(request.items(), request.reply())), null);
    }

    // An answer cut off after its object closed still names sound items; one cut off inside it names none, which
    // must not read as a judge that found nothing finished.
    private static @Nullable JsonArray apply(Request request, @Nullable String answer, @Nullable Integer cutOffAt) {
        var finished = finished(answer, request.items());
        if (finished.isEmpty()) {
            if (cutOffAt != null) {
                EventLogger.warn(CATEGORY, request.agentName(), request.channelType(),
                        "Checklist close-out answer ran past its %d-token limit, so the list was left as it was"
                                .formatted(cutOffAt));
            } else {
                EventLogger.info(CATEGORY, request.agentName(), request.channelType(),
                        "Checklist close-out: the reply finished no open item");
            }
            return null;
        }
        var closed = CheckListTool.completing(request.items(), finished);
        if (!CheckListTool.storeIfUnchanged(request.conversationId(), request.storedAt(), closed)) {
            EventLogger.info(CATEGORY, request.agentName(), request.channelType(),
                    "Checklist close-out dropped: a later list was stored first");
            return null;
        }
        ConversationTurnStream.checklistClosed(request.conversationId(), closed);
        EventLogger.info(CATEGORY, request.agentName(), request.channelType(),
                "Checklist close-out marked items %s completed".formatted(finished));
        return closed;
    }

    public static List<ChatMessage> messages(JsonArray items, String reply) {
        return List.of(ChatMessage.system(SYSTEM_PROMPT), ChatMessage.user(
                "Checklist:\n" + CheckListTool.numbered(items) + "\nReply:\n<reply>\n" + capped(reply) + "\n</reply>"));
    }

    /**
     * The open items of {@code items} that {@code answer} names finished, each with the words of the reply that finish
     * it; anything else in it is ignored.
     */
    public static Set<Integer> finished(@Nullable String answer, JsonArray items) {
        var out = new TreeSet<Integer>();
        var named = ReplyJson.lenientObject(answer).map(o -> o.get("finished")).orElse(null);
        if (named == null || !named.isJsonArray()) return out;
        for (JsonElement el : named.getAsJsonArray()) {
            if (!el.isJsonObject() || !hasQuote(el.getAsJsonObject())) continue;
            var item = el.getAsJsonObject().get("item");
            if (item == null || !item.isJsonPrimitive()) continue;
            var text = item.getAsJsonPrimitive().getAsString().trim();
            if (!text.matches("\\d{1,4}")) continue;
            int n = Integer.parseInt(text);
            if (n >= 1 && n <= items.size() && CheckListTool.isOpen(items.get(n - 1))) out.add(n);
        }
        return out;
    }

    // The prompt asks for the words that finish each item as the judge's evidence; one named without them is a guess.
    private static boolean hasQuote(JsonObject entry) {
        var quote = entry.get("quote");
        return quote != null && quote.isJsonPrimitive() && quote.getAsJsonPrimitive().isString()
                && !quote.getAsString().isBlank();
    }

    /** {@code reply} as the call carries it: whole up to {@link #REPLY_CAP}, else its head and tail. */
    public static String capped(String reply) {
        if (reply.length() <= REPLY_CAP) return reply;
        int headEnd = REPLY_CAP / 2;
        int tailStart = reply.length() - REPLY_CAP / 2;
        if (Character.isHighSurrogate(reply.charAt(headEnd - 1))) headEnd--;
        if (Character.isLowSurrogate(reply.charAt(tailStart))) tailStart++;
        return reply.substring(0, headEnd) + "\n\n[" + (tailStart - headEnd) + " characters left out]\n\n"
                + reply.substring(tailStart);
    }
}
