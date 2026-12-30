import agents.AgentRunner;
import agents.AgentRunner.RunResult;
import agents.ToolRegistry;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import jobs.ToolRegistrationJob;
import llm.LlmTypes.FunctionCall;
import llm.ProviderRegistry;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConfigService;
import services.ConversationService;
import services.ConversationTurnStream.Unsaved;
import services.CutOffSteps;
import services.RestartWarning;
import services.Tx;
import services.compression.ContentHash;
import tools.CheckListTool;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * Tests for the AgentRunner core execution loop: synchronous run(), provider
 * resolution, tool-call cycling, and queue interaction. Uses an embedded HTTP
 * server to mock the LLM provider — zero mocks, real H2 DB.
 */
class AgentRunnerCoreTest extends TransactionalUnitTest {

    private HttpServer llmServer;
    private int port;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
    }

    @AfterEach
    void teardown() {
        if (llmServer != null) {
            llmServer.stop(0);
            llmServer = null;
        }
    }

    // --- Provider resolution ---

    @Test
    void runReturnsErrorWhenNoProviderConfigured() {
        var agent = createAgent("no-provider-agent", "nonexistent", "model");
        var convo = ConversationService.create(agent, "web", "user1");

        var result = AgentRunner.run(agent, convo, "Hello");

        assertNotNull(result);
        assertTrue(result.response().contains("No LLM provider configured"),
                "Should return provider error, got: " + result.response());

        // User message should still be persisted
        var messages = ConversationService.loadRecentMessages(convo);
        assertFalse(messages.isEmpty(), "User message should be persisted even on provider error");
    }

    @Test
    void anAgentWhoseProviderIsMissingRunsOnItsFallbackModel() throws Exception {
        var model = new AtomicReference<String>();
        startLlmServer(exchange -> {
            var json = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes()))
                    .getAsJsonObject();
            model.set(json.get("model").getAsString());
            var resp = simpleResponse("from the fallback");
            LlmReplyFixture.send(exchange, resp);
        });
        configureProvider();
        var agent = createAgent("fallback-serves-agent", "removed-provider", "removed-model");
        agent.fallbackProvider = "core-provider";
        agent.fallbackModelId = "test-model";
        agent.save();
        var convo = ConversationService.create(agent, "web", "user1");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Hello");

        assertEquals("from the fallback", result.response());
        assertEquals("test-model", model.get(), "the fallback's own model, not the missing provider's");
    }

    @Test
    void anAgentWhoseProviderIsMissingNeverReachesAnotherConfiguredProvider() throws Exception {
        var called = new AtomicBoolean();
        startLlmServer(exchange -> {
            called.set(true);
            var resp = simpleResponse("from a provider the agent never named");
            LlmReplyFixture.send(exchange, resp);
        });
        configureProvider();
        var agent = createAgent("no-fallback-agent", "removed-provider", "removed-model");
        var convo = ConversationService.create(agent, "web", "user1");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Hello");

        assertTrue(result.response().contains("No LLM provider configured")
                && result.response().contains("'removed-provider'"), "got: " + result.response());
        assertFalse(called.get(), "the prompt must not reach a provider the agent never named");
    }

    // --- Simple completion (no tool calls) ---

    @Test
    void runCompletesWithSimpleResponse() throws Exception {
        startLlmServer(simpleResponse("Hello, I am your assistant!"));
        configureProvider();

        var agent = createAgent("simple-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        // Commit so virtual thread transactions can see the rows
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Hi there");

        assertEquals("Hello, I am your assistant!", result.response());

        JPA.em().clear();
        var messages = ConversationService.loadRecentMessages(
                ConversationService.findById(convo.id));
        assertTrue(messages.size() >= 2,
                "Should have user + assistant messages, got " + messages.size());
    }

    @Test
    void aStoredChecklistReachesTheModelWhenTheCallThatSetItIsGone() throws Exception {
        var lastMessage = new AtomicReference<String>();
        startLlmServer(exchange -> {
            var messages = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes()))
                    .getAsJsonObject().getAsJsonArray("messages");
            lastMessage.set(messages.get(messages.size() - 1).toString());
            var resp = simpleResponse("Carrying on.");
            LlmReplyFixture.send(exchange, resp);
        });
        configureProvider();
        var agent = createAgent("checklist-reminder-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");
        convo.checklist = "[{\"content\":\"Fix the parser\",\"status\":\"in_progress\",\"activeForm\":\"Fixing the parser\"}]";
        convo.checklistUpdatedAt = Instant.now();
        convo.save();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        runOnVirtualThread(agent, convo, "Carry on");

        assertNotNull(lastMessage.get(), "the provider must have been called");
        assertTrue(lastMessage.get().contains(CheckListTool.REMINDER_HEADING), lastMessage.get());
        assertTrue(lastMessage.get().contains("[in progress] Fixing the parser"), lastMessage.get());
    }

    @Test
    void theCallARestartCutOffReachesTheModelBesideTheNextMessage() throws Exception {
        var lastMessage = new AtomicReference<String>();
        startLlmServer(exchange -> {
            var messages = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes()))
                    .getAsJsonObject().getAsJsonArray("messages");
            lastMessage.set(messages.get(messages.size() - 1).getAsJsonObject().get("content").getAsString());
            LlmReplyFixture.send(exchange, simpleResponse("Let me look first."));
        });
        configureProvider();
        var agent = createAgent("cut-off-step-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");
        ConversationService.appendUserMessage(convo, "Email Priya");
        ConversationService.appendStopMarker(convo.id, new Unsaved("", "",
                List.of(new FunctionCall("send_email", "{\"to\":\"priya@example.com\"}"))), RestartWarning.RESTARTING);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        runOnVirtualThread(agent, convo, "Email Priya");

        assertNotNull(lastMessage.get(), "the provider must have been called");
        var note = lastMessage.get().substring(Math.max(0, lastMessage.get().indexOf("\n" + CutOffSteps.HEADING)));
        var history = Tx.run(() -> ConversationService.loadRecentMessages(ConversationService.findById(convo.id)));
        assertEquals(CutOffSteps.note(history), note);
        assertTrue(note.contains("\n- send_email {\"to\":\"priya@example.com\"}\n"), note);
    }

    @Test
    void theNoteOfACutOffCallGoesOnceTheAgentHasMadeTheCallAgain() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        startLlmServer(exchange -> {
            var messages = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes()))
                    .getAsJsonObject().getAsJsonArray("messages");
            requests.add(messages.toString());
            LlmReplyFixture.send(exchange, requests.size() > 1 ? simpleResponse("It is noon.") : """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":null,
                    "tool_calls":[{"id":"call_1","type":"function","function":{"name":"datetime","arguments":"{\\"action\\":\\"now\\"}"}}]},
                    "finish_reason":"tool_calls"}],
                    "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""");
        });
        configureProvider();
        var agent = createAgent("cut-off-again-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");
        ConversationService.appendUserMessage(convo, "What time is it?");
        ConversationService.appendStopMarker(convo.id, new Unsaved("", "",
                List.of(new FunctionCall("datetime", "{\"action\":\"now\"}"))), RestartWarning.RESTARTING);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        runOnVirtualThread(agent, convo, "What time is it?");
        runOnVirtualThread(agent, convo, "Thanks");

        assertEquals(3, requests.size(), requests::toString);
        assertTrue(requests.getFirst().contains(CutOffSteps.HEADING), requests.getFirst());
        assertFalse(requests.getLast().contains(CutOffSteps.HEADING), requests.getLast());
    }

    // --- JCLAW-178: ollama-local end-to-end ---

    @Test
    void agentBoundToOllamaLocalReceivesCannedResponse() throws Exception {
        // Pin the routing path: Config DB seed → ProviderRegistry refresh →
        // forConfig substring match on "ollama" → OllamaProvider HTTP call →
        // canned response surfaces back to the agent.
        startLlmServer(simpleResponse("Hello from local Ollama"));
        configureOllamaLocal();

        var agent = createAgent("ollama-local-agent", "ollama-local", "qwen2.5");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Hi there");

        assertEquals("Hello from local Ollama", result.response(),
                "agent bound to ollama-local should receive the mocked response");
    }

    // --- Tool call loop ---

    @Test
    void runExecutesToolCallAndContinues() throws Exception {
        // First LLM call returns a tool call, second returns final text
        var callCount = new AtomicInteger(0);
        startLlmServer(exchange -> {
            String body;
            if (callCount.getAndIncrement() == 0) {
                body = """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"Let me check.",
                    "tool_calls":[{"id":"call_1","type":"function","function":{"name":"datetime","arguments":"{\\"action\\":\\"now\\"}"}}]},
                    "finish_reason":"tool_calls"}],
                    "usage":{"prompt_tokens":10,"completion_tokens":5}}""";
            } else {
                body = simpleResponse("The current time is 2026-04-13T18:00:00Z.");
            }
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();
        // Register the datetime tool so execute() finds it
        new ToolRegistrationJob().doJob();

        var agent = createAgent("tool-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "What time is it?");

        assertEquals("The current time is 2026-04-13T18:00:00Z.", result.response());
        assertTrue(callCount.get() >= 2, "Should have made at least 2 LLM calls (initial + after tool)");
    }

    // --- Truncation handling ---

    @Test
    void runHandlesTruncatedToolCall() throws Exception {
        // LLM returns a tool call with finish_reason=length (truncated)
        startLlmServer(exchange -> {
            var body = """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"I was trying to help but got cut off.",
                "tool_calls":[{"id":"call_t","type":"function","function":{"name":"datetime","arguments":"{\\"acti"}}]},
                "finish_reason":"length"}],
                "usage":{"prompt_tokens":10,"completion_tokens":4096}}""";
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var agent = createAgent("trunc-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Do something complex");

        // Should return the partial content, not execute the truncated tool
        assertNotNull(result.response());
        assertTrue(result.response().contains("I was trying to help"),
                "Should return the partial content, got: " + result.response());
    }

    @Test
    void runFlagsEmptyToolCallsTruncationOnRunResult() throws Exception {
        // JCLAW-291: a final non-tool-call assistant turn that comes back with
        // finish_reason=length is the silent-truncation case the production
        // bug surfaced — the existing isTruncationFinish guards required
        // pending tool_calls to fire, so a plain reply truncated by
        // max_tokens slipped through with no warning. After this fix the
        // RunResult and the persisted Message both carry the truncated flag.
        startLlmServer(exchange -> {
            var body = """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"Here is the start of my answer but it gets cut o"},
                "finish_reason":"length"}],
                "usage":{"prompt_tokens":42,"completion_tokens":256}}""";
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var agent = createAgent("empty-tc-trunc-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Write a long answer please");

        assertNotNull(result.response());
        assertTrue(result.response().contains("Here is the start of my answer"),
                "Should return the partial reply text, got: " + result.response());
        assertTrue(result.truncated(),
                "RunResult.truncated must be true on empty-toolCalls finish_reason=length");

        // Persisted Message row should also carry the flag so the chat UI can
        // surface the marker on /messages reload without re-introspecting
        // provider responses.
        List<Message> rows = Message.find(
                "conversation = ?1 AND role = ?2 ORDER BY id ASC",
                convo, MessageRole.ASSISTANT.value).fetch();
        assertFalse(rows.isEmpty(), "Should have persisted at least one assistant message");
        Message lastAssistant = rows.getLast();
        assertTrue(lastAssistant.truncated,
                "Persisted assistant Message must carry truncated=true");
    }

    // --- Max tool rounds ---

    @Test
    void runStopsAfterMaxToolRounds() throws Exception {
        // LLM always returns a tool call — should stop after maxToolRounds
        ConfigService.set("chat.maxToolRounds", "2");

        startLlmServer(exchange -> {
            var body = """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"",
                "tool_calls":[{"id":"call_%d","type":"function","function":{"name":"datetime","arguments":"{\\"action\\":\\"now\\"}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":10,"completion_tokens":5}}"""
                    .formatted(System.nanoTime());
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();
        new ToolRegistrationJob().doJob();

        var agent = createAgent("loop-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Loop forever");

        assertTrue(result.response().contains("maximum number of tool execution rounds"),
                "Should report max rounds reached, got: " + result.response());
    }

    // --- Conversation queuing ---

    @Test
    void runQueuesWhenConversationBusy() throws Exception {
        var llmCalled = new CountDownLatch(1);
        var llmGate = new CountDownLatch(1);
        startLlmServer(exchange -> {
            llmCalled.countDown();
            try { llmGate.await(10, TimeUnit.SECONDS); } catch (InterruptedException _) {}
            var body = simpleResponse("First response");
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var agent = createAgent("queue-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var agentId = agent.id;
        var convoId = convo.id;

        // Start first run (will block at LLM call)
        var firstResult = new AtomicReference<RunResult>();
        var t1 = Thread.ofVirtual().start(() -> {
            var a = Tx.run(() -> (Agent) Agent.findById(agentId));
            var c = Tx.run(() -> (Conversation) Conversation.findById(convoId));
            firstResult.set(AgentRunner.run(a, c, "First message"));
        });

        // The first run acquires the queue before it calls the model.
        assertTrue(llmCalled.await(10, TimeUnit.SECONDS), "the first run reached the model");

        // Second run on a new virtual thread should be queued
        var a2 = Tx.run(() -> (Agent) Agent.findById(agentId));
        var c2 = Tx.run(() -> (Conversation) Conversation.findById(convoId));
        var secondResult = AgentRunner.run(a2, c2, "Second message");

        assertTrue(secondResult.response().contains("queued"),
                "Second concurrent run should be queued, got: " + secondResult.response());

        llmGate.countDown();
        t1.join(10_000);

        // The queued message drains and both turns release with the generations they held.
        AwaitFixture.awaitIdle(convoId);
    }

    @Test
    void runHandlesMaxTokensFinishReason() throws Exception {
        // JCLAW-76 ground: Bedrock / Anthropic return finish_reason="max_tokens"
        // when output is cut off (vs OpenAI's "length"). Both must be treated as
        // truncation — otherwise the incomplete tool-call JSON flows into Gson
        // and throws EOFException downstream.
        startLlmServer(exchange -> {
            var body = """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"Partial answer about the weather",
                "tool_calls":[{"id":"call_m","type":"function","function":{"name":"datetime","arguments":"{\\"act"}}]},
                "finish_reason":"max_tokens"}],
                "usage":{"prompt_tokens":10,"completion_tokens":4096}}""";
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var agent = createAgent("max-tokens-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Tell me a long story");

        assertNotNull(result.response());
        assertTrue(result.response().contains("Partial answer"),
                "max_tokens finish_reason must behave like length — return partial, "
                        + "don't run truncated tool, got: " + result.response());
    }

    @Test
    void runHandlesMalformedToolCallJson() throws Exception {
        // Tool-call with a valid finish_reason="tool_calls" but syntactically
        // broken JSON arguments. The runner must recover gracefully rather
        // than bubble a parse exception to the caller.
        startLlmServer(exchange -> {
            var body = """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"",
                "tool_calls":[{"id":"bad","type":"function","function":{"name":"datetime","arguments":"{not valid json"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":10,"completion_tokens":5}}""";
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();
        new ToolRegistrationJob().doJob();

        var agent = createAgent("bad-json-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        // The assertion we care about: runOnVirtualThread does not throw.
        // Whatever response message the runner ends up with is less important
        // than the invariant that malformed JSON doesn't crash the loop.
        var result = runOnVirtualThread(agent, convo, "Do something");
        assertNotNull(result);
        assertNotNull(result.response());
    }

    // --- LLM error handling ---

    @Test
    void runReturnsErrorOnLlmFailure() throws Exception {
        startLlmServer(exchange -> {
            exchange.sendResponseHeaders(500, 0);
            exchange.close();
        });
        configureProvider();

        var agent = createAgent("error-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Hello");

        assertTrue(result.response().contains("error") || result.response().contains("sorry"),
                "Should return error message, got: " + result.response());
    }

    // --- max_tokens clamp (context-window headroom) ---

    @Test
    void passesConfiguredMaxTokensThroughWhenPromptFits() throws Exception {
        var captured = new AtomicReference<Integer>();
        startLlmServer(capturingHandler(captured, simpleResponse("ok")));
        configureProvider(); // contextWindow=100000, maxTokens=4096 — tiny prompt fits easily

        var agent = createAgent("fit-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        runOnVirtualThread(agent, convo, "Hi");

        assertEquals(4096, captured.get(),
                "Small prompt should pass configured max_tokens through unchanged");
    }

    @Test
    void clampsMaxTokensWhenConfiguredValueExceedsHeadroom() throws Exception {
        var captured = new AtomicReference<Integer>();
        startLlmServer(capturingHandler(captured, simpleResponse("ok")));

        // Pathological config: maxTokens equal to contextWindow — the bug
        // pattern that produced the OpenRouter 400. Any prompt at all pushes
        // promptTokens + maxTokens > contextWindow.
        ConfigService.set("provider.core-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.core-provider.apiKey", "sk-test");
        ConfigService.set("provider.core-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":2000,\"maxTokens\":2000}]");
        ProviderRegistry.refresh();

        var agent = createAgent("clamp-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        runOnVirtualThread(agent, convo, "Hello world");

        var sent = captured.get();
        assertNotNull(sent, "max_tokens should still be set on the outgoing request");
        assertTrue(sent < 2000,
                "Clamped max_tokens should be below the configured cap when prompt eats headroom, got: " + sent);
        assertTrue(sent >= 256,
                "Clamped max_tokens should honor MIN_OUTPUT_TOKENS floor, got: " + sent);
    }

    @Test
    void omitsMaxTokensWhenModelHasNoConfiguredCap() throws Exception {
        var captured = new AtomicReference<Integer>();
        var seen = new AtomicBoolean(false);
        startLlmServer(exchange -> {
            var bodyBytes = exchange.getRequestBody().readAllBytes();
            var body = new String(bodyBytes);
            var json = JsonParser.parseString(body).getAsJsonObject();
            seen.set(true);
            if (json.has("max_tokens")) {
                captured.set(json.get("max_tokens").getAsInt());
            }
            var resp = simpleResponse("ok");
            LlmReplyFixture.send(exchange, resp);
        });
        ConfigService.set("provider.core-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.core-provider.apiKey", "sk-test");
        ConfigService.set("provider.core-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":0}]");
        ProviderRegistry.refresh();

        var agent = createAgent("nocap-agent", "core-provider", "test-model");
        var convo = ConversationService.create(agent, "web", "user1");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        runOnVirtualThread(agent, convo, "Hi");

        assertTrue(seen.get(), "LLM server should have received a request");
        assertNull(captured.get(),
                "max_tokens must be omitted when model has no configured cap; got: " + captured.get());
    }

    // --- Helpers ---

    private HttpHandler capturingHandler(
            AtomicReference<Integer> captured, String responseBody) {
        return exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes());
            var json = JsonParser.parseString(body).getAsJsonObject();
            if (json.has("max_tokens")) {
                captured.set(json.get("max_tokens").getAsInt());
            }
            LlmReplyFixture.send(exchange, responseBody);
        };
    }

    // --- What an earlier large tool result reads as (JF-1405) ---

    @Test
    void anAgentWithTheRetrieveToolOffIsToldAnEarlierResultCannotBeFetchedAgainAndNeverSeesTheToolNamed()
            throws Exception {
        var sent = firstRequestAfterALargeResult("no-retrieve-agent", false);

        assertEquals("[tool result elided: web_fetch returned 5000 chars earlier in this conversation; "
                + "the full text cannot be fetched again]", toolResultSent(sent, "c1"));
        assertFalse(sent.contains("ccr_retrieve"), "no note or tool definition names it: " + sent);
    }

    @Test
    void anAgentWithTheRetrieveToolOnIsToldTheHandleOfAnEarlierResult() throws Exception {
        var sent = firstRequestAfterALargeResult("retrieve-agent", true);

        assertEquals("[tool result elided: web_fetch returned 5000 chars earlier in this conversation; "
                + "call ccr_retrieve(\"" + ContentHash.handle(EARLIER_RESULT)
                + "\") if you need the full text again]", toolResultSent(sent, "c1"));
    }

    @Test
    void aResultThatLeavesTheNewestMessagesDuringATurnIsStubbedWithNoHandleForAnAgentWithTheRetrieveToolOff()
            throws Exception {
        ToolRegistryFixture.canonicalForTest();
        var bodies = new CopyOnWriteArrayList<String>();
        startLlmServer(exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int call = bodies.size();
            LlmReplyFixture.send(exchange, call <= 5 ? """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"",
                    "tool_calls":[{"id":"call_%d","type":"function","function":{"name":"datetime","arguments":"{\\"action\\":\\"now\\"}"}}]},
                    "finish_reason":"tool_calls"}],
                    "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(call) : simpleResponse("done"));
        });
        configureProvider();
        var agent = createAgent("no-retrieve-rounds-agent", "core-provider", "test-model");
        var off = new AgentToolConfig();
        off.agent = agent;
        off.toolName = "ccr_retrieve";
        off.enabled = false;
        off.save();
        var convo = ConversationService.create(agent, "web", "user1");
        ConversationService.appendUserMessage(convo, "fetch the page");
        ConversationService.appendAssistantMessage(convo, "",
                "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"web_fetch\",\"arguments\":\"{}\"}}");
        ConversationService.appendToolResult(convo, "c1", EARLIER_RESULT);
        ConversationService.appendAssistantMessage(convo, "fetched", null);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        ToolRegistry.invalidateDisabledToolsCache(agent);

        assertEquals("done", runOnVirtualThread(agent, convo, "what time is it, five times over?").response());

        assertEquals(EARLIER_RESULT, toolResultSent(bodies.getFirst(), "c1"), "inside the newest messages at first");
        assertEquals("[tool result elided: web_fetch returned 5000 chars earlier in this conversation; "
                + "the full text cannot be fetched again]", toolResultSent(bodies.getLast(), "c1"));
    }

    private static final String EARLIER_RESULT = "x".repeat(5_000);

    /**
     * The first request a turn sends after an earlier turn's large {@code web_fetch} result has left the newest twelve
     * messages, for an agent with {@code ccr_retrieve} on or off.
     */
    private String firstRequestAfterALargeResult(String name, boolean retrieveOn) throws Exception {
        ToolRegistryFixture.canonicalForTest();
        var bodies = new CopyOnWriteArrayList<String>();
        startLlmServer(exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            LlmReplyFixture.send(exchange, simpleResponse("done"));
        });
        configureProvider();
        var agent = createAgent(name, "core-provider", "test-model");
        if (!retrieveOn) {
            var off = new AgentToolConfig();
            off.agent = agent;
            off.toolName = "ccr_retrieve";
            off.enabled = false;
            off.save();
        }
        var convo = ConversationService.create(agent, "web", "user1");
        ConversationService.appendUserMessage(convo, "fetch the page");
        ConversationService.appendAssistantMessage(convo, "",
                "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"web_fetch\",\"arguments\":\"{}\"}}");
        ConversationService.appendToolResult(convo, "c1", EARLIER_RESULT);
        ConversationService.appendAssistantMessage(convo, "fetched", null);
        IntStream.rangeClosed(2, 7).forEach(turn -> {
            ConversationService.appendUserMessage(convo, "ask " + turn);
            ConversationService.appendAssistantMessage(convo, "answer " + turn, null);
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        ToolRegistry.invalidateDisabledToolsCache(agent);

        assertEquals("done", runOnVirtualThread(agent, convo, "what did the page say?").response());
        return bodies.getFirst();
    }

    /** The content a request body sent for the tool result answering {@code callId}. */
    private static String toolResultSent(String body, String callId) {
        for (var element : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            if ("tool".equals(message.get("role").getAsString()) && message.has("tool_call_id")
                    && callId.equals(message.get("tool_call_id").getAsString())) {
                return message.get("content").getAsString();
            }
        }
        throw new AssertionError("no tool result for " + callId + " in " + body);
    }

    private Agent createAgent(String name, String provider, String model) {
        var agent = new Agent();
        agent.name = name;
        agent.modelProvider = provider;
        agent.modelId = model;
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private void startLlmServer(HttpHandler handler) throws Exception {
        llmServer = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", handler);
        llmServer.start();
        port = llmServer.getAddress().getPort();
    }

    private void startLlmServer(String staticResponse) throws Exception {
        startLlmServer(exchange -> {
            LlmReplyFixture.send(exchange, staticResponse);
        });
    }

    private void configureProvider() {
        ConfigService.set("provider.core-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.core-provider.apiKey", "sk-test");
        ConfigService.set("provider.core-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
    }

    private void configureOllamaLocal() {
        // Mirror the production seed shape: sentinel apiKey because
        // ProviderRegistry rejects blank-key rows, baseUrl pointing at the
        // test mock instead of localhost:11434.
        ConfigService.set("provider.ollama-local.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.ollama-local.apiKey", "ollama-local");
        ConfigService.set("provider.ollama-local.models",
                "[{\"id\":\"qwen2.5\",\"name\":\"Qwen 2.5\",\"contextWindow\":131072,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
    }

    private static String simpleResponse(String content) {
        return """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(
                content.replace("\"", "\\\""));
    }

    private RunResult runOnVirtualThread(Agent agent, Conversation convo, String message) throws Exception {
        var agentId = agent.id;
        var convoId = convo.id;
        var resultRef = new AtomicReference<RunResult>();
        var errorRef = new AtomicReference<Exception>();

        var thread = Thread.ofVirtual().start(() -> {
            try {
                var a = Tx.run(() -> (Agent) Agent.findById(agentId));
                var c = Tx.run(() -> (Conversation) Conversation.findById(convoId));
                resultRef.set(AgentRunner.run(a, c, message));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "AgentRunner.run should complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }
}
