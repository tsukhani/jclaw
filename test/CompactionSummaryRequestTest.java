import agents.AgentRunner;
import agents.CompactionGate;
import agents.SummaryModels;
import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import llm.LlmTypes.ModelInfo;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SessionCompaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.SessionCompactor;
import services.Tx;
import slash.Commands;
import utils.AppClock;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntFunction;

/**
 * JF-154 end to end: a chat compacts once its prompt reaches the token trigger, however large the window, and the
 * summary call reuses the agent's own request — its system prompt, history and tools — with the instruction last,
 * and never runs a tool; {@code /compact} sends the same request. On the 1,000,000-token window here the trigger's
 * default (JF-159) is its 150,000-token cap, which the long seeded histories pass; the keys are held absent by
 * {@link CompactionDefaults}.
 */
class CompactionSummaryRequestTest extends TransactionalUnitTest {

    private static final String PROVIDER = "jf154-compaction";
    private static final String MODEL = "jf154-model";
    private static final String TOOL = "counter_bump";
    private static final List<String> SECTIONS = List.of("Goals and constraints", "Decisions",
            "Identifiers and facts", "Open questions and errors", "Next steps");

    private HttpServer llmServer;
    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger toolRuns = new AtomicInteger();

    @BeforeEach
    void setup() {
        CompactionDefaults.reset();
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    @AfterEach
    void teardown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            for (var key : List.of("baseUrl", "apiKey", "models")) ConfigService.delete("provider." + PROVIDER + "." + key);
            ProviderRegistry.refresh();
            CircuitBreakers.remove(PROVIDER);
        } finally {
            CompactionDefaults.reset();
        }
    }

    @Test
    void theTokenTriggerIsOnByDefaultAtItsCapOnThisWindow() {
        var window = new ModelInfo(MODEL, MODEL, 1_000_000, 4096, false);
        assertTrue(SessionCompactor.shouldCompact(150_000, window));
        assertFalse(SessionCompactor.shouldCompact(149_999, window));
    }

    @Test
    void theSummaryCallSendsTheAgentsOwnPrefixAndToolsWithTheInstructionLast() throws Exception {
        startProviderBy(request -> text(isSummary(request) ? SummaryFixture.asSummaryInJson("SUMMARY-JF154") : "Reply"));
        // SessionCompactorTest pins the user's messages carried ahead of the summary; here the prompt ends on it alone.
        ConfigService.set(SessionCompactor.VERBATIM_USER_TOKENS_KEY, "0");
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf154-prefix");
        seed(convo, 4, 40);
        commit();

        ToolRegistryFixture.withTools(List.of(countingTool()), () -> {
            run(agent, convo, "First question");
            seed(convo, 24, 32_000);
            commit();
            // Past the trigger on a window that takes it: sent as it is, the summary written beside it (JF-367).
            run(agent, convo, "Second question");
            awaitCompaction(convo.id);
            run(agent, convo, "Third question");
        });

        assertEquals(4, requests.size(), () -> "three turns and one summary, but: " + describe(requests));
        var summaries = requests.stream().filter(CompactionSummaryRequestTest::isSummary).toList();
        var turnRequests = requests.stream().filter(r -> !isSummary(r)).toList();
        assertEquals(1, summaries.size());
        var turnOne = turnRequests.getFirst().getAsJsonArray("messages");
        var summary = summaries.getFirst().getAsJsonArray("messages");
        var turnThree = turnRequests.get(2).getAsJsonArray("messages");
        assertFalse(content(turnRequests.get(1).getAsJsonArray("messages").get(0))
                .contains(SessionCompactor.PRIOR_SUMMARY_HEADER), "the turn past the trigger went uncompacted");

        // Everything turn one sent but its trailing clock message is the summary call's prefix.
        int shared = turnOne.size() - 1;
        assertEquals(slice(turnOne, 0, shared), slice(summary, 0, shared));
        assertEquals(List.of(TOOL), toolNames(turnRequests.getFirst()));
        assertEquals(turnRequests.getFirst().get("tools"), summaries.getFirst().get("tools"));
        assertEquals(turnRequests.get(1).get("tools"), summaries.getFirst().get("tools"),
                "the turn whose prefix is summarized");
        var instruction = summary.get(summary.size() - 1).getAsJsonObject();
        assertEquals("user", instruction.get("role").getAsString());
        assertEquals(SECTIONS, headings(instruction.get("content").getAsString()));

        // The summarized turns and the turns the next one keeps verbatim are the stored rows, split on a user row.
        var summarized = slice(summary, 1, summary.size() - 1);
        var kept = slice(turnThree, 1, turnThree.size() - 1);
        assertEquals("user", kept.getFirst().getAsJsonObject().get("role").getAsString());
        var sent = new ArrayList<String>();
        for (var m : summarized) sent.add(roleAndContent(m));
        for (var m : kept) sent.add(roleAndContent(m));
        assertEquals(storedRows(convo.id), sent);

        var stored = latestCompaction(convo.id);
        assertEquals(content(summary.get(0)) + "\n\n" + SessionCompactor.PRIOR_SUMMARY_HEADER + "\n\n"
                + SessionCompactor.segmentLabel(stored) + "\n\n" + SummaryFixture.asSummary("SUMMARY-JF154"), content(turnThree.get(0)));
        assertEquals(SummaryFixture.asSummary("SUMMARY-JF154"), stored.summary);
        assertEquals(summarized.size(), stored.turnCount);
    }

    @Test
    void aToolCallReplyIsRetriedOnceWithoutToolsAndItsToolNeverRuns() throws Exception {
        var summaryCalls = new AtomicInteger();
        startProviderBy(request -> !isSummary(request) ? text("Reply.")
                : summaryCalls.incrementAndGet() == 1 ? toolCall() : text(SummaryFixture.asSummaryInJson("SUMMARY-AFTER-RETRY")));
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf154-retry");
        seed(convo, 24, 32_000);
        commit();

        var result = new AtomicReference<AgentRunner.RunResult>();
        ToolRegistryFixture.withTools(List.of(countingTool()), () -> {
            result.set(run(agent, convo, "Next?"));
            awaitCompaction(convo.id);
        });

        var summaries = requests.stream().filter(CompactionSummaryRequestTest::isSummary).toList();
        assertEquals(3, requests.size(), "the turn, the summary and its retry");
        assertEquals(2, summaries.size());
        assertEquals(List.of(TOOL), toolNames(summaries.getFirst()));
        var retry = summaries.get(1);
        assertFalse(retry.has("tools"), "the retry carries no tools");
        var retryMessages = retry.getAsJsonArray("messages");
        assertEquals(List.of("system", "user"), roles(retryMessages));
        assertEquals(SECTIONS, headings(content(retryMessages.get(0))));
        assertEquals(0, toolRuns.get());
        assertEquals(SummaryFixture.asSummary("SUMMARY-AFTER-RETRY"), latestCompaction(convo.id).summary);
        assertEquals("Reply.", result.get().response());
        assertEquals(0L, (long) Tx.run(() -> Message.count("conversation.id = ?1 AND role = ?2",
                convo.id, MessageRole.TOOL.value)));
    }

    @Test
    void bothHalvesOfTheTriggerAtZeroOrBelowLeaveALongChatUncompactedOnALargeWindow() throws Exception {
        startProvider(n -> text("Reply " + n));
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf154-off");
        seed(convo, 24, 32_000);
        ConfigService.set(SessionCompactor.TRIGGER_PERCENT_KEY, "0");
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, "0");
        commit();

        run(agent, convo, "Next?");
        run(agent, convo, "And then?");
        ConfigService.set(SessionCompactor.TRIGGER_PERCENT_KEY, "-1");
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, "-1");
        commit();
        run(agent, convo, "And after that?");

        assertEquals(3, requests.size(), "one call a turn, no summary call");
        assertNull(Tx.run(() -> SessionCompaction.findLatest(Conversation.findById(convo.id))));
    }

    @Test
    void slashCompactSendsTheRequestATurnSendsWithTheInstructionLast() throws Exception {
        startProvider(n -> text(n == 2 ? SummaryFixture.asSummaryInJson("SUMMARY-SLASH") : "Reply " + n));
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf154-slash");
        seed(convo, 12, 400);
        commit();

        var result = new AtomicReference<Commands.Result>();
        ToolRegistryFixture.withTools(List.of(countingTool()), () -> {
            run(agent, convo, "First question");
            result.set(slashCompact(agent, convo, null));
        });

        assertEquals(2, requests.size(), "the turn, then the /compact summary");
        var turn = requests.getFirst().getAsJsonArray("messages");
        var summary = requests.get(1).getAsJsonArray("messages");
        assertEquals(List.of(TOOL), toolNames(requests.getFirst()));
        assertEquals(requests.getFirst().get("tools"), requests.get(1).get("tools"));
        // The summarized rows follow the turn's own system message, as the turn sent them.
        int shared = summary.size() - 1;
        assertEquals(slice(turn, 0, shared), slice(summary, 0, shared));
        var instruction = summary.get(shared).getAsJsonObject();
        assertEquals("user", instruction.get("role").getAsString());
        assertEquals(SECTIONS, headings(instruction.get("content").getAsString()));
        assertEquals(SummaryFixture.asSummary("SUMMARY-SLASH"), latestCompaction(convo.id).summary);
        assertTrue(result.get().responseText().startsWith("> Conversation Compacted"), result.get().responseText());
    }

    @Test
    void aSlashCompactHintFollowsTheInstruction() throws Exception {
        startProvider(_ -> text(SummaryFixture.asSummaryInJson("SUMMARY-HINTED")));
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf154-hint");
        seed(convo, 12, 400);
        commit();

        ToolRegistryFixture.withTools(List.of(countingTool()), () -> slashCompact(agent, convo, "focus on the ledger"));

        assertEquals(1, requests.size());
        assertEquals(List.of(TOOL), toolNames(requests.getFirst()));
        var messages = requests.getFirst().getAsJsonArray("messages");
        var instruction = content(messages.get(messages.size() - 1));
        assertEquals(SECTIONS, headings(instruction));
        assertTrue(instruction.endsWith("\n\nAdditional user guidance for this summary: focus on the ledger"), instruction);
    }

    @Test
    void aToolCallReplyToSlashCompactIsRetriedWithoutToolsAndItsToolNeverRuns() throws Exception {
        startProvider(n -> n == 1 ? toolCall() : text(SummaryFixture.asSummaryInJson("SUMMARY-SLASH-RETRY")));
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf154-slash-retry");
        seed(convo, 12, 400);
        commit();

        var result = new AtomicReference<Commands.Result>();
        ToolRegistryFixture.withTools(List.of(countingTool()), () -> result.set(slashCompact(agent, convo, null)));

        assertEquals(2, requests.size(), "the summary, then its retry");
        assertEquals(List.of(TOOL), toolNames(requests.getFirst()));
        var retry = requests.get(1);
        assertFalse(retry.has("tools"), "the retry carries no tools");
        var retryMessages = retry.getAsJsonArray("messages");
        assertEquals(List.of("system", "user"), roles(retryMessages));
        assertEquals(SECTIONS, headings(content(retryMessages.get(0))));
        assertEquals(0, toolRuns.get());
        assertEquals(SummaryFixture.asSummary("SUMMARY-SLASH-RETRY"), latestCompaction(convo.id).summary);
        assertTrue(result.get().responseText().startsWith("> Conversation Compacted"), result.get().responseText());
    }

    @Test
    void slashCompactOnAChatPastTheHistoryLimitSummarizesItsOldestRowsFirstInChunks() throws Exception {
        startProvider(n -> text(SummaryFixture.asSummaryInJson("SUMMARY " + n)));
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf159-slash");
        // A millisecond apart, so no chunk's floor can share a timestamp with the row before it.
        var tick = new AtomicLong(Instant.now().minusSeconds(60).toEpochMilli());
        AppClock.runWith(new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(tick.incrementAndGet()); }
        }, () -> seed(convo, 30, 40));
        ConfigService.set("chat.maxContextMessages", "12");
        commit();

        var result = new AtomicReference<Commands.Result>();
        ToolRegistryFixture.withTools(List.of(countingTool()), () -> result.set(slashCompact(agent, convo, null)));

        // The newest 12 rows, 18-29, fit /compact's budget and stay: rows 0-11 past the limit, then 12-17.
        assertEquals(2, requests.size());
        var rows = storedContents(convo.id);
        var inputs = new ArrayList<String>();
        for (var request : requests) {
            assertFalse(request.has("tools"), "rows the turn never loaded go as the transcript");
            inputs.add(content(request.getAsJsonArray("messages").get(1)));
        }
        // Each chunk goes alone, with no earlier summary folded in (JF-161).
        assertTrue(inputs.getFirst().startsWith("[USER] " + rows.getFirst()), inputs.getFirst());
        assertTrue(inputs.get(1).startsWith("[USER] " + rows.get(12)), inputs.get(1));
        assertFalse(inputs.get(1).contains(rows.get(18)), inputs.get(1));
        assertEquals(2L, (long) Tx.run(() -> SessionCompaction.count("conversation.id = ?1", convo.id)));
        assertEquals("""
                > Conversation Compacted

                Summarized 18 earlier messages in 2 summary calls; the summaries the agent reads in their place \
                come to ~74 tokens. Older messages remain in history and will stop being shipped to the model \
                starting next turn.""", result.get().responseText());
    }

    @Test
    void slashCompactOnAChatNeedingMoreThanEightCallsFinishesAndSaysHowManyItMade() throws Exception {
        startProvider(n -> text(SummaryFixture.asSummaryInJson("SUMMARY " + n)));
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf161-slash");
        var tick = new AtomicLong(Instant.now().minusSeconds(60).toEpochMilli());
        AppClock.runWith(new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(tick.incrementAndGet()); }
        }, () -> seed(convo, 120, 40));
        ConfigService.set("chat.maxContextMessages", "12");
        commit();

        var result = new AtomicReference<Commands.Result>();
        ToolRegistryFixture.withTools(List.of(countingTool()), () -> result.set(slashCompact(agent, convo, null)));

        // The newest 12 rows, 108-119, fit /compact's budget and stay: nine chunks of 12 rows before them.
        assertEquals(9, requests.size());
        var rows = storedContents(convo.id);
        var last = content(requests.getLast().getAsJsonArray("messages").get(1));
        assertTrue(last.startsWith("[USER] " + rows.get(96)), last);
        assertEquals(9L, (long) Tx.run(() -> SessionCompaction.count("conversation.id = ?1", convo.id)));
        // Nine summaries of 148 characters, "SUMMARY 1" to "SUMMARY 9" under the five sections: 333 tokens at four a token.
        assertEquals("""
                > Conversation Compacted

                Summarized 108 earlier messages in 9 summary calls; the summaries the agent reads in their place \
                come to ~333 tokens. Older messages remain in history and will stop being shipped to the model \
                starting next turn.""", result.get().responseText());
    }

    // ─── A summary the provider refuses as too long (JF-421) ────────────

    private static final String TOO_LONG = "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"This "
            + "model's maximum context length is 8192 tokens.\"}}";

    // 24 rows of 8,000 tokens: the tail's 45,000 tokens keep rows 20-23, so a summary plans rows 0-19, 640,000
    // characters; its oldest half is rows 0-9.

    @Test
    void aSummaryTheProviderRefusesAsTooLongIsMadeFromTheOldestHalfAndTheRestFollows() throws Exception {
        startProviderRefusingOver(400_000);
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf421-half");
        seedTicking(convo, 24, 32_000);
        commit();
        var rows = Tx.run(() -> SessionCompactor.snapshotParentMessages(Conversation.findById(convo.id)));

        var result = new AtomicReference<SessionCompactor.CompactionResult>();
        ToolRegistryFixture.withTools(List.of(countingTool()), () -> result.set(compactAsTheGateDoes(agent, convo)));

        assertTrue(result.get().compacted(), "reason=" + result.get().skipReason());
        assertEquals(20, result.get().turnsCompacted());
        assertEquals(4, result.get().calls(), "the turn's request and its transcript, without tool output, the half, the rest");
        assertEquals(5, requests.size());
        assertEquals(SessionCompactor.renderTurns(rows.subList(0, 10), 0) + "\n\n" + SessionCompactor.TRANSCRIPT_END,
                content(requests.get(3).getAsJsonArray("messages").get(1)));
        assertEquals(SessionCompactor.renderTurns(rows.subList(10, 20), 600) + "\n\n" + SessionCompactor.TRANSCRIPT_END,
                content(requests.get(4).getAsJsonArray("messages").get(1)));
        JPA.em().clear();
        assertEquals(List.of(SummaryFixture.asSummary("SUMMARY 1"), SummaryFixture.asSummary("SUMMARY 2")), Tx.run(() -> {
            var out = new ArrayList<String>();
            for (Object o : SessionCompaction.find("conversation.id = ?1 ORDER BY id", convo.id).fetch()) {
                out.add(((SessionCompaction) o).summary);
            }
            return out;
        }));
        assertEquals(rows.get(20).createdAt(), Tx.run(() -> ((Conversation) Conversation.findById(convo.id)).compactionSince));
    }

    @Test
    void aSummaryRefusedOnEveryTryGivesAReasonWithoutTheProvidersMessageAndLogsIt() throws Exception {
        startProviderRefusingOver(0);
        var agent = createAgent();
        var convo = ConversationService.create(agent, "web", "u-jf421-refused");
        seedTicking(convo, 24, 32_000);
        commit();

        var result = new AtomicReference<SessionCompactor.CompactionResult>();
        var events = new AtomicReference<List<EventLogger.Captured>>();
        ToolRegistryFixture.withTools(List.of(countingTool()), () -> events.set(EventLogger.captureForTest(
                () -> result.set(compactAsTheGateDoes(agent, convo)))));

        assertEquals(SessionCompactor.CompactionResult.skipped("The summary failed on 4 tries (last: too large for the "
                + "summary model). The older messages are kept as they are."), result.get());
        assertEquals(5, requests.size(), "the turn's request and its transcript, then three smaller tries");
        var refusal = "HTTP 400 from " + PROVIDER + ": " + TOO_LONG;
        assertEquals(List.of(("Compaction on the turn's request failed for conversation %d (%s); retrying on the "
                + "transcript").formatted(convo.id, refusal), ("Compaction for conversation %d gave up after 4 tries and "
                + "keeps the older messages as they are: all 20 messages (%s); all 20 messages without tool output "
                + "(%<s); the oldest 10 of 20 messages without tool output (%<s); the oldest 4 of 20 messages without "
                + "tool output (%<s)").formatted(convo.id, refusal)), events.get().stream()
                .filter(e -> "compaction".equals(e.category())).map(EventLogger.Captured::message).toList());
        JPA.em().clear();
        assertEquals(0L, (long) Tx.run(() -> SessionCompaction.count("conversation.id = ?1", convo.id)));
        assertNull(Tx.run(() -> ((Conversation) Conversation.findById(convo.id)).compactionSince));
    }

    // ─── Helpers ────────────────────────────────────────────────────────

    /** One compaction as the gate runs it after a reply: the agent's own model, on its next turn's request. */
    private static SessionCompactor.CompactionResult compactAsTheGateDoes(Agent agent, Conversation convo) {
        var fresh = Tx.run(() -> (Agent) Agent.findById(agent.id));
        var conv = Tx.run(() -> (Conversation) Conversation.findById(convo.id));
        var own = new SummaryModels.Choice(ProviderRegistry.get(PROVIDER), MODEL);
        var summary = SummaryModels.resolve(fresh, conv, () -> own, "web");
        var turn = CompactionGate.nextTurnRequest(fresh, convo.id);
        assertNotNull(turn);
        return SessionCompactor.compact(convo.id, summary.first().label(), turn, summary, false, null,
                summary.callTokens(own.info()), SessionCompactor.MAX_SUMMARY_CALLS);
    }

    /** {@link #seed} a millisecond apart, so no cut shares a timestamp with the row before it. */
    private static void seedTicking(Conversation convo, int rows, int chars) {
        var tick = new AtomicLong(Instant.now().minusSeconds(60).toEpochMilli());
        AppClock.runWith(new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(tick.incrementAndGet()); }
        }, () -> seed(convo, rows, chars));
    }

    /** A provider that refuses each request longer than {@code maxChars} with a 400 naming the context length. */
    private void startProviderRefusingOver(int maxChars) throws Exception {
        var answered = new AtomicInteger();
        serve(exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(JsonParser.parseString(body).getAsJsonObject());
            if (body.length() > maxChars) {
                var error = TOO_LONG.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, error.length);
                exchange.getResponseBody().write(error);
                exchange.close();
                return;
            }
            LlmReplyFixture.send(exchange, text(SummaryFixture.asSummaryInJson("SUMMARY " + answered.incrementAndGet())));
        });
    }

    /** {@code /compact} as web chat runs it, on a thread with no transaction of its own. */
    private static Commands.Result slashCompact(Agent agent, Conversation convo, String hint) throws Exception {
        var result = new AtomicReference<Commands.Result>();
        var error = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var a = Tx.run(() -> (Agent) Agent.findById(agent.id));
                var c = Tx.run(() -> (Conversation) Conversation.findById(convo.id));
                result.set(Commands.execute(Commands.Command.COMPACT, a, "web", c.peerId, c, hint, true));
            } catch (Exception e) {
                error.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "/compact must finish within 60 s");
        if (error.get() != null) throw error.get();
        return result.get();
    }

    private Agent createAgent() {
        var agent = new Agent();
        agent.name = "jf154-agent";
        agent.modelProvider = PROVIDER;
        agent.modelId = MODEL;
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private void startProvider(IntFunction<String> replyForCall) throws Exception {
        var calls = new AtomicInteger();
        startProviderBy(_ -> replyForCall.apply(calls.incrementAndGet()));
    }

    /** A provider answering each request by what it asks, for a turn and a summary that run at the same time. */
    private void startProviderBy(Function<JsonObject, String> replyFor) throws Exception {
        serve(exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var request = JsonParser.parseString(body).getAsJsonObject();
            requests.add(request);
            LlmReplyFixture.send(exchange, replyFor.apply(request));
        });
    }

    /** {@code handler} as the provider's chat endpoint, the provider configured to call it. */
    private void serve(HttpHandler handler) throws Exception {
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", handler);
        llmServer.start();
        ConfigService.set("provider." + PROVIDER + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + PROVIDER + ".apiKey", "sk-test");
        ConfigService.set("provider." + PROVIDER + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"JF-154\",\"contextWindow\":1000000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
    }

    private static String text(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(content);
    }

    private static String toolCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                  "finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(TOOL);
    }

    private ToolRegistry.Tool countingTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return TOOL; }
            @Override public String description() { return "Counts its runs"; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                toolRuns.incrementAndGet();
                return "counted";
            }
        };
    }

    /** Alternating user and assistant rows of {@code chars} characters of ledger prose, which tokenizes near 4 characters a token. */
    private static void seed(Conversation convo, int rows, int chars) {
        Tx.run(() -> {
            var managed = (Conversation) Conversation.findById(convo.id);
            for (int r = 0; r < rows; r++) {
                var sb = new StringBuilder(chars + 120);
                sb.append("Row ").append(r).append(' ').append(convo.peerId).append('.');
                for (int i = 0; sb.length() < chars; i++) {
                    sb.append(" Note ").append(i).append(": the ledger for account ").append(r * 10_000 + i)
                            .append(" lists invoices, refunds and adjustments in order.");
                }
                if (r % 2 == 0) ConversationService.appendUserMessage(managed, sb.toString());
                else ConversationService.appendAssistantMessage(managed, sb.toString(), null);
            }
        });
    }

    private static void commit() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    private static AgentRunner.RunResult run(Agent agent, Conversation convo, String message) throws Exception {
        var result = new AtomicReference<AgentRunner.RunResult>();
        var error = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var a = Tx.run(() -> (Agent) Agent.findById(agent.id));
                var c = Tx.run(() -> (Conversation) Conversation.findById(convo.id));
                result.set(AgentRunner.run(a, c, message));
            } catch (Exception e) {
                error.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "the turn must finish within 60 s");
        if (error.get() != null) throw error.get();
        return result.get();
    }

    /** Each request in order: a summary, or a turn named by its question, the message ahead of the trailing clock. */
    private static String describe(List<JsonObject> sent) {
        var out = new ArrayList<String>();
        for (var request : sent) {
            var messages = request.getAsJsonArray("messages");
            if (isSummary(request)) {
                out.add("summary(" + messages.size() + " messages)");
                continue;
            }
            // Shown however it is shaped: the request this names is the one the test did not expect.
            var question = messages.size() < 2 ? "?" : String.valueOf(messages.get(messages.size() - 2).getAsJsonObject().get("content"));
            out.add("turn(" + (question.length() > 40 ? question.substring(0, 40) + "..." : question) + ", " + messages.size() + " messages)");
        }
        return String.join("; ", out);
    }

    /** Whether {@code request} is a summary call: its instruction is last, or the system prompt of a transcript. */
    private static boolean isSummary(JsonObject request) {
        var messages = request.getAsJsonArray("messages");
        for (var m : List.of(messages.get(0), messages.get(messages.size() - 1))) {
            var content = m.getAsJsonObject().get("content");
            if (content != null && content.isJsonPrimitive() && content.getAsString().contains(SummaryFixture.SUMMARY_REQUEST_MARK)) {
                return true;
            }
        }
        return false;
    }

    private static void awaitCompaction(Long conversationId) {
        var running = CompactionGate.runningForTest(conversationId);
        if (running == null) return;
        try {
            running.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the compaction did not end", e);
        }
    }

    private static SessionCompaction latestCompaction(Long conversationId) {
        JPA.em().clear();
        var latest = Tx.run(() -> SessionCompaction.findLatest(Conversation.findById(conversationId)));
        assertNotNull(latest, "a summary was stored");
        return latest;
    }

    /** Every stored row's content, oldest first. */
    private static List<String> storedContents(Long conversationId) {
        JPA.em().clear();
        return Tx.run(() -> {
            var out = new ArrayList<String>();
            for (Object o : Message.find("conversation.id = ?1 ORDER BY createdAt, id", conversationId).fetch()) {
                out.add(((Message) o).content);
            }
            return out;
        });
    }

    private static List<String> storedRows(Long conversationId) {
        JPA.em().clear();
        return Tx.run(() -> {
            var out = new ArrayList<String>();
            for (Object o : Message.find("conversation.id = ?1 ORDER BY createdAt, id", conversationId).fetch()) {
                var m = (Message) o;
                out.add(m.role + ": " + m.content);
            }
            // The turn's own reply is stored after the call that the comparison reads.
            out.removeLast();
            return out;
        });
    }

    private static List<JsonElement> slice(JsonArray array, int from, int to) {
        var out = new ArrayList<JsonElement>();
        for (int i = from; i < to; i++) out.add(array.get(i));
        return out;
    }

    private static String content(JsonElement message) {
        return message.getAsJsonObject().get("content").getAsString();
    }

    private static String roleAndContent(JsonElement message) {
        return message.getAsJsonObject().get("role").getAsString() + ": " + content(message);
    }

    private static List<String> roles(JsonArray messages) {
        var out = new ArrayList<String>();
        for (var m : messages) out.add(m.getAsJsonObject().get("role").getAsString());
        return out;
    }

    private static List<String> toolNames(JsonObject request) {
        var out = new ArrayList<String>();
        if (!request.has("tools")) return out;
        for (var t : request.getAsJsonArray("tools")) {
            out.add(t.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
        }
        return out;
    }

    private static List<String> headings(String instruction) {
        return instruction.lines().filter(l -> l.startsWith("### ")).map(l -> l.substring(4)).toList();
    }
}
