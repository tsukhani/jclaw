import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import agents.SkillLoader;
import agents.TaskRunSink;
import agents.ToolContext;
import agents.ToolRegistry;
import channels.TelegramChannel;
import channels.TelegramReactionNotifier;
import channels.TelegramReactionNotifier.ReactionDelta;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import tools.ConfirmationRequestTool;
import tools.SubagentSpawnTool;
import tools.TaskTool;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * A turn that carries a tool allow-list is offered only those tools. Its system prompt has to say
 * the same: the Tool Catalog section once listed the agent's whole set, so a fenced task or its
 * subagent named, and tried, tools it could not call. Read off the request the model is sent.
 *
 * <p>JF-148: an operator-only tool is offered, and named in the catalog, only on a turn the owner started. The cases
 * follow {@code agent_spawn} (JF-164), {@code exec} (JF-1058) and {@code jclaw_api}, each of which a custom agent has
 * only once the operator grants it (JF-288, JF-293): the fixture's agent is granted the first two in setup and
 * {@code jclaw_api} by each case.
 *
 * <p>Starts from the canonical registry through {@link ToolRegistryFixture}: what is checked is what the native
 * registry offers.
 */
class FencedPromptCatalogTest extends TransactionalUnitTest {

    private static final String REPLY = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""";
    private static final Set<String> ALLOWED = Set.of("web_search", "datetime");
    private static final Pattern CATALOG_ROW = Pattern.compile("(?m)^\\| `([A-Za-z0-9_.-]+)` \\|");
    private static final String JCLAW_API = "jclaw_api";
    private static final String OPERATOR_TOOL = "agent_spawn";
    private static final String EXEC = "exec";
    /** The operator-only tools the fixture's agent holds once granted: the Chrome tools are opt-in and it is granted none. */
    private static final Set<String> OPERATOR_ONLY = Set.of(JCLAW_API, OPERATOR_TOOL, EXEC);
    private static final String JCLAW_API_SKILL = "jclaw-api";
    private static final String OPERATOR_SKILL = "hand-off";
    private static final String SHELL_SKILL = "shell-only";
    /** Needs the shell and {@code web_fetch}, which every turn is offered. */
    private static final String SHELL_AND_WEB_SKILL = "shell-and-web";
    /** The skills that need nothing but one of {@link #OPERATOR_ONLY}. */
    private static final Set<String> OPERATOR_SKILLS = Set.of(JCLAW_API_SKILL, OPERATOR_SKILL, SHELL_SKILL);
    private static final Pattern SKILL_NAME = Pattern.compile("<name>([^<]+)</name>");

    // Own provider name: breakers are keyed by provider in a process-global registry.
    private final String provider = "fenced-prompt-" + UUID.randomUUID().toString().substring(0, 8);
    private final AtomicReference<String> systemPrompt = new AtomicReference<>();
    private final AtomicReference<Set<String>> requestTools = new AtomicReference<>();
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer llmServer;
    private Long agentId;

    @BeforeEach
    void setup() throws Exception {
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            systemPrompt.set(body.getAsJsonObject().getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString());
            var tools = new TreeSet<String>();
            if (body.getAsJsonObject().has("tools")) {
                for (var tool : body.getAsJsonObject().getAsJsonArray("tools")) {
                    tools.add(tool.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
                }
            }
            requestTools.set(tools);
            requests.incrementAndGet();
            LlmReplyFixture.send(exchange, REPLY);
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"agent-model\",\"name\":\"Agent\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
        ToolRegistryFixture.canonicalForTest();

        var agent = AgentService.create(provider + "-agent", provider, "agent-model");
        agent.enabled = true;
        agent.save();
        agentId = agent.id;
        for (var granted : List.of(OPERATOR_TOOL, EXEC)) {
            var row = new AgentToolConfig();
            row.agent = agent;
            row.toolName = granted;
            row.enabled = true;
            row.save();
        }
        // The catalog section is written only for an agent that has a skill to check against it.
        var skill = AgentService.workspacePath(agent.name).resolve("skills").resolve("notes");
        Files.createDirectories(skill);
        Files.writeString(skill.resolve("SKILL.md"), """
                ---
                name: notes
                description: Keep short notes
                ---
                # Notes
                Write the note down.
                """);
        // Needs nothing but the operator-only tool, as the shipped jclaw-api skill needs nothing but jclaw_api.
        var handOffSkill = AgentService.workspacePath(agent.name).resolve("skills").resolve(OPERATOR_SKILL);
        Files.createDirectories(handOffSkill);
        Files.writeString(handOffSkill.resolve("SKILL.md"), """
                ---
                name: hand-off
                description: Hand work to another agent
                metadata:
                  jclaw-tools: agent_spawn
                ---
                # Hand-off
                Call agent_spawn.
                """);
        // Declared as the shipped jclaw-api skill declares it: it needs nothing but the tool.
        var apiSkill = AgentService.workspacePath(agent.name).resolve("skills").resolve(JCLAW_API_SKILL);
        Files.createDirectories(apiSkill);
        Files.writeString(apiSkill.resolve("SKILL.md"), """
                ---
                name: jclaw-api
                description: Operate JClaw itself from chat
                metadata:
                  jclaw-tools: jclaw_api
                ---
                # JClaw API
                Call jclaw_api.
                """);
        writeSkill(agent.name, SHELL_SKILL, "exec");
        writeSkill(agent.name, SHELL_AND_WEB_SKILL, "exec web_fetch");
        SkillLoader.clearCache();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    @AfterEach
    void teardown() {
        ToolRegistryFixture.release();
        llmServer.stop(0);
        CircuitBreakers.remove(provider);
        for (var suffix : new String[] {"baseUrl", "apiKey", "models"}) {
            ConfigService.delete("provider." + provider + "." + suffix);
        }
        ProviderRegistry.refresh();
    }

    @Test
    void aFencedFireIsToldOnlyAboutTheToolsItsTaskAllows() throws Exception {
        fire(null);
        var open = catalogTools();
        fire(ALLOWED);
        var fenced = catalogTools();

        assertTrue(open.stream().anyMatch(name -> !ALLOWED.contains(name)),
                "control: without a list the catalog names tools outside it, so the check below can fail: " + open);
        assertEquals(new TreeSet<>(ALLOWED), fenced, "the prompt's catalog must match what the fire can call");
    }

    @Test
    void aTurnInAConversationThatCarriesAListIsToldOnlyAboutThoseTools() throws Exception {
        var conversationId = Tx.run(() -> {
            Agent agent = Agent.findById(agentId);
            var conversation = ConversationService.create(agent, "web", null);
            conversation.enabledToolNames = "[\"web_search\",\"datetime\"]";
            conversation.save();
            return conversation.id;
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        onVirtualThread(() -> {
            var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
            var conversation = Tx.run(() -> ConversationService.findById(conversationId));
            AgentRunner.run(agent, conversation, "hello");
        });

        assertEquals(new TreeSet<>(ALLOWED), catalogTools(),
                "a fenced task's subagent runs in such a conversation, and its prompt must match its tools");
    }

    // ── JF-148: an operator-only tool is offered only where the owner reads the reply alone ──

    @Test
    void aCustomAgentIsOfferedJclawApiAndItsSkillOnlyOnceTheOperatorGrantsIt() throws Exception {
        var before = syncTurn("web", null);
        assertTrue(before.offered().contains(OPERATOR_TOOL), "control: the tool it was granted is there: " + before.offered());

        grantJclawApi();
        var after = syncTurn("web", null);

        assertEquals(new Turn(without(after.offered(), JCLAW_API), without(after.catalog(), JCLAW_API),
                without(after.skills(), JCLAW_API_SKILL)), before, "without the grant, the same turn less the tool and its skill");
        assertTrue(after.offered().contains(JCLAW_API), "granted, the operator's own chat is offered it: " + after.offered());
        assertTrue(after.catalog().contains(JCLAW_API), "and the prompt says so: " + after.catalog());
        assertTrue(after.skills().contains(JCLAW_API_SKILL), "and lists its skill: " + after.skills());
    }

    @Test
    void anOwnersTelegramTurnIsOfferedTheOperatorOnlyToolsAndToldAboutThem() throws Exception {
        grantJclawApi();

        var owners = new LinkedHashMap<String, Turn>();
        owners.put("the owner's Telegram DM", streamedTurn("telegram", "4242", true));
        owners.put("the owner's Slack DM", streamedTurn("slack", "D456", true));

        owners.forEach((who, owner) -> {
            assertTrue(owner.offered().containsAll(OPERATOR_ONLY), who + " keeps the tools: " + owner.offered());
            assertTrue(owner.catalog().containsAll(OPERATOR_ONLY), who + ", and the prompt says so: " + owner.catalog());
            assertTrue(owner.skills().containsAll(OPERATOR_SKILLS), who + ", and lists their skills: " + owner.skills());
        });
    }

    @Test
    void aTurnTheOwnerDoesNotReadAloneLosesTheOperatorOnlyToolsAndNothingElse() throws Exception {
        grantJclawApi();
        var web = syncTurn("web", null);
        assertTrue(web.offered().containsAll(OPERATOR_ONLY), "control: the operator's own chat is offered them: " + web.offered());
        assertTrue(web.skills().containsAll(OPERATOR_SKILLS), "control: and lists their skills: " + web.skills());

        var others = new LinkedHashMap<String, Turn>();
        others.put("a non-owner's Telegram DM", streamedTurn("telegram", "5151", false));
        others.put("a non-owner in a Telegram group", streamedTurn("telegram", "-100300", false));
        others.put("the owner in a Telegram group", streamedTurn("telegram", "-100200", true));
        others.put("the owner in a Slack channel", streamedTurn("slack", "C123", true));
        // SlackInbound binds owner-initiated only against a saved owner, so with none every sender is a guest.
        others.put("a Slack DM on a binding with no owner saved", streamedTurn("slack", "D123", false));
        others.put("WhatsApp", streamedTurn("whatsapp", "15550001111", false));
        others.put("a hosted app", syncTurn("app", "an-app"));

        var expected = new Turn(withoutOperatorOnly(web.offered()), withoutOperatorOnly(web.catalog()),
                withoutOperatorSkills(web.skills()));
        // Only a Telegram chat carries the Yes/No question confirmation_request asks (JF-1398).
        var confirm = ConfirmationRequestTool.TOOL_NAME;
        assertFalse(web.offered().contains(confirm), "control: web chat is not offered it: " + web.offered());
        var onTelegram = new Turn(with(expected.offered(), confirm), with(expected.catalog(), confirm),
                expected.skills());
        others.forEach((who, turn) -> assertEquals(who.contains("Telegram") ? onTelegram : expected, turn, who));
    }

    @Test
    void aVoiceTurnKeepsTheOperatorOnlyTools() throws Exception {
        grantJclawApi();

        var voice = streamedTurn("voice", "admin", false);

        assertTrue(voice.offered().containsAll(OPERATOR_ONLY), "voice needs the operator's session: " + voice.offered());
        assertTrue(voice.catalog().containsAll(OPERATOR_ONLY), voice.catalog().toString());
        assertTrue(voice.skills().containsAll(OPERATOR_SKILLS), voice.skills().toString());
    }

    @Test
    void anOwnersReactionInTheirDmIsTheOwnersTurn() throws Exception {
        grantJclawApi();
        var botToken = "jf148-reaction-" + UUID.randomUUID();
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(botToken, telegram.telegramUrl());
            try {
                var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
                TelegramReactionNotifier.handleReaction(agent, botToken, "4242",
                        new ReactionDelta("4242", "private", 7, "4242", "@owner", List.of("👍"), List.of()));

                AwaitFixture.await().untilAsserted(() -> assertEquals(1, requests.get(), "the reaction ran a turn"));
                var reaction = lastTurn();
                AwaitFixture.await().untilAsserted(() ->
                        assertEquals(1, telegram.countRequests("sendMessage"), "the reply went to the DM"));

                assertTrue(reaction.offered().containsAll(OPERATOR_ONLY), reaction.offered().toString());
                assertTrue(reaction.catalog().containsAll(OPERATOR_ONLY), reaction.catalog().toString());
            } finally {
                TelegramChannel.clearForTest(botToken);
            }
        }
    }

    @Test
    void aFireIsOfferedTheOperatorOnlyToolsOnlyWhenItsTaskIsOfTheOperatorsOrigin() throws Exception {
        grantJclawApi();

        var operatorFire = fireTask(newTask("web"));
        var guestFire = fireTask(newTask("telegram"));

        assertTrue(operatorFire.offered().containsAll(OPERATOR_ONLY), operatorFire.offered().toString());
        assertTrue(operatorFire.catalog().containsAll(OPERATOR_ONLY), operatorFire.catalog().toString());
        assertEquals(new Turn(withoutOperatorOnly(operatorFire.offered()), withoutOperatorOnly(operatorFire.catalog()),
                withoutOperatorSkills(operatorFire.skills())), guestFire, "a task with nothing recorded but its origin");
    }

    @Test
    void aTaskTheOwnerMadeInTheirDmKeepsTheOperatorOnlyToolsOnEveryFire() throws Exception {
        grantJclawApi();
        var taskId = taskMadeOn("telegram", "4242", true, "jf148-owner-dm");

        var first = fireTask(taskId);
        var second = fireTask(taskId);

        assertTrue(first.offered().containsAll(OPERATOR_ONLY), "first fire: " + first.offered());
        assertTrue(second.offered().containsAll(OPERATOR_ONLY), "second fire: " + second.offered());
        assertTrue(second.catalog().containsAll(OPERATOR_ONLY), second.catalog().toString());
    }

    @Test
    void aTaskMadeInAGroupOrByAGuestFiresWithoutTheOperatorOnlyTools() throws Exception {
        grantJclawApi();
        var control = fireTask(taskMadeOn("telegram", "4242", true, "jf148-control"));
        assertTrue(control.offered().containsAll(OPERATOR_ONLY), "control: " + control.offered());

        var expected = new Turn(withoutOperatorOnly(control.offered()), withoutOperatorOnly(control.catalog()),
                withoutOperatorSkills(control.skills()));
        assertEquals(expected, fireTask(taskMadeOn("telegram", "-100200", true, "jf148-group")),
                "made by the owner in a group");
        assertEquals(expected, fireTask(taskMadeOn("telegram", "5151", false, "jf148-guest")), "made by a guest");
    }

    @Test
    void anOwnersMessageQueuedBehindATurnIsStillTheOwnersWhenDrained() throws Exception {
        grantJclawApi();

        var drained = drainedTurn(true);

        assertTrue(drained.offered().containsAll(OPERATOR_ONLY), drained.offered().toString());
        assertTrue(drained.catalog().containsAll(OPERATOR_ONLY), drained.catalog().toString());
    }

    @Test
    void aGuestsMessageQueuedBehindATurnIsStillTheGuestsWhenDrained() throws Exception {
        grantJclawApi();

        var drained = drainedTurn(false);

        assertEquals(Set.of(), intersection(drained.offered(), OPERATOR_ONLY));
        assertEquals(Set.of(), intersection(drained.catalog(), OPERATOR_ONLY));
    }

    @Test
    void anOwnersMessageQueuedOnTheSyncPathIsStillTheOwnersWhenDrained() throws Exception {
        grantJclawApi();
        var peerId = "4242";
        var conversationId = conversation("telegram", peerId);
        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        long held = ConversationQueue.tryAcquireOwnership(conversationId,
                new ConversationQueue.QueuedMessage("running turn", "telegram", peerId, agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, held, "the running turn holds the conversation");
        try {
            // As a Telegram reaction's turn takes it in: the synchronous dispatch, under the inbound bind.
            onVirtualThread(() -> DangerousActionGate.withOwnerInitiated(true, "telegram", peerId, () -> {
                AgentRunner.processInboundForAgent(agent, "telegram", peerId, "mine", (_, _) -> {});
                return null;
            }));
            assertEquals(0, requests.get(), "the message was queued, not run");

            var drained = ConversationQueue.drain(conversationId, held);
            assertEquals(1, drained.size(), "the message waits behind the turn");
            QueueDrainOrchestrator.runOwned(conversationId, held, drained);
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, requests.get(), "the drained message ran one turn"));
            // The drained run releases the conversation once its own end finds nothing more queued.
            AwaitFixture.awaitIdle(conversationId);
        } finally {
            ConversationQueue.releaseOwnership(conversationId);
        }

        var drained = lastTurn();
        assertTrue(drained.offered().containsAll(OPERATOR_ONLY), drained.offered().toString());
    }

    @Test
    void anOwnersBackgroundWorkWakesItsChatAsTheOwners() throws Exception {
        grantJclawApi();

        var woken = wokenTurn(true);

        assertTrue(woken.offered().containsAll(OPERATOR_ONLY), woken.offered().toString());
    }

    @Test
    void aGuestsBackgroundWorkWakesItsChatAsTheGuests() throws Exception {
        grantJclawApi();

        var woken = wokenTurn(false);

        assertEquals(Set.of(), intersection(woken.offered(), OPERATOR_ONLY));
    }

    // JF-1169: another agent's chat in the same group shares the channel and peer the inbound turn was bound for.
    @Test
    void theOwnersGroupTurnIsTheirsInItsOwnChatAndNotInAnotherAgentsChatInTheGroup() throws Exception {
        var group = "-100777";
        var ownersChat = conversation("telegram", group);
        var othersChat = Tx.run(() -> ConversationService.create(
                AgentService.create(provider + "-other", provider, "agent-model"), "telegram", group).id);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var rulings = new CompletableFuture<List<Boolean>>();
        var unobserve = AgentRunner.observeRequestSavesForTest(id -> {
            if (id.equals(ownersChat)) {
                rulings.complete(List.of(DangerousActionGate.ownerInitiatedIn(ownersChat),
                        DangerousActionGate.ownerInitiatedIn(othersChat)));
            }
        });
        try {
            var sink = new ChannelTurnStopTest.RecordingSink();
            onVirtualThread(() -> DangerousActionGate.withOwnerInitiated(true, "telegram", group, () -> {
                AgentRunner.processInboundForAgentStreaming(Tx.run(() -> (Agent) Agent.findById(agentId)), "telegram",
                        group, "hello", _ -> sink, List.of(), "supergroup", false);
                return null;
            }));
            sink.awaitEnd();
        } finally {
            unobserve.run();
        }

        assertEquals(List.of(true, false), rulings.get(30, TimeUnit.SECONDS),
                "[the owner's chat, another agent's chat in the group] from inside the owner's group turn");
    }

    // JF-1221: an agent_spawn callee chat takes its caller's channel and peer, so it shares B's own group key.
    @Test
    void anAgentsGroupMessageLandsInItsOwnChatAndNotInItsNewerHandOffChat() throws Exception {
        var group = "-100881";
        var handOff = handOffIn(group, true);

        var turn = ownersGroupTurnOfTheCallee(group, handOff);

        assertEquals(List.of(handOff.ownChat(), List.of(false, false, true)), turn,
                "[landed in, the tag in [A's chat, the hand-off chat, B's own chat]]");
    }

    @Test
    void anAgentWithNoChatOfItsOwnInTheGroupGetsATopLevelOneAndNotItsHandOffChat() throws Exception {
        var group = "-100882";
        var handOff = handOffIn(group, false);

        var turn = ownersGroupTurnOfTheCallee(group, handOff);

        var topLevel = Tx.run(() -> JPA.em().createQuery("SELECT c.id FROM Conversation c WHERE c.agent.id = :agent"
                        + " AND c.channelType = 'telegram' AND c.peerId = :peer AND " + ConversationService.TOP_LEVEL, Long.class)
                .setParameter("agent", agentId).setParameter("peer", group).getResultList());
        assertEquals(List.of(topLevel, List.of(false, false, true)), List.of(List.of(turn.getFirst()), turn.get(1)),
                "[[landed in], the tag in [A's chat, the hand-off chat, the chat landed in]]");
    }

    // ── JF-1058: a skill that needs the shell leaves a guest's turn only when it needs nothing else ──

    @Test
    void aSkillNeedingOnlyTheShellLeavesAGuestsPromptAndOneAlsoNeedingAnOfferedToolStays() throws Exception {
        var shellSkills = Set.of(SHELL_SKILL, SHELL_AND_WEB_SKILL);

        var web = syncTurn("web", null);
        var guest = streamedTurn("telegram", "-100300", false);

        assertEquals(shellSkills, intersection(web.skills(), shellSkills), "control: the operator's own chat lists both");
        assertEquals(Set.of(SHELL_AND_WEB_SKILL), intersection(guest.skills(), shellSkills));
        assertEquals(Set.of(), intersection(guest.offered(), Set.of(EXEC)), "while the turn is not offered the shell");
    }

    /** What one turn put in front of the model: the request's tools, the prompt's Tool Catalog and its skills. */
    private record Turn(Set<String> offered, Set<String> catalog, Set<String> skills) {}

    private static Set<String> with(Set<String> names, String name) {
        var more = new TreeSet<>(names);
        more.add(name);
        return more;
    }

    /** {@code names} less the tools a turn the owner does not read alone is never offered. */
    private static Set<String> withoutOperatorOnly(Set<String> names) {
        var rest = new TreeSet<>(names);
        rest.removeAll(OPERATOR_ONLY);
        return rest;
    }

    private static Set<String> withoutOperatorSkills(Set<String> names) {
        var rest = new TreeSet<>(names);
        rest.removeAll(OPERATOR_SKILLS);
        return rest;
    }

    private static Set<String> without(Set<String> names, String name) {
        var rest = new TreeSet<>(names);
        rest.remove(name);
        return rest;
    }

    private static Set<String> intersection(Set<String> names, Set<String> others) {
        var both = new TreeSet<>(names);
        both.retainAll(others);
        return both;
    }

    private Turn lastTurn() {
        return new Turn(requestTools.get(), catalogTools(), skillNames());
    }

    private void grantJclawApi() {
        Tx.run(() -> {
            var row = new AgentToolConfig();
            row.agent = Agent.findById(agentId);
            row.toolName = JCLAW_API;
            row.enabled = true;
            row.save();
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        ToolRegistry.invalidateDisabledToolsCache(Tx.run(() -> (Agent) Agent.findById(agentId)));
        // The skill list is cached with the agent's tool grants applied.
        SkillLoader.clearCache();
    }

    /** A skill in {@code agentName}'s workspace that declares it needs {@code tools}. */
    private static void writeSkill(String agentName, String name, String tools) throws IOException {
        var folder = AgentService.workspacePath(agentName).resolve("skills").resolve(name);
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("SKILL.md"), """
                ---
                name: %s
                description: Needs %s
                metadata:
                  jclaw-tools: %s
                ---
                # %s
                """.formatted(name, tools, tools, name));
    }

    /** A hand-off from agent A's chat to the fixture's agent B in {@code group}; {@code ownChat} null when B has none. */
    private record HandOff(Long callerChat, Long ownChat, Long calleeChat) {}

    /** A's chat, then B's own chat when {@code calleeHasOwnChat}, then B's newer hand-off chat under A's, with its run. */
    private HandOff handOffIn(String group, boolean calleeHasOwnChat) {
        var handOff = Tx.run(() -> {
            var caller = AgentService.create(provider + "-caller", provider, "agent-model");
            Agent callee = Agent.findById(agentId);
            var callerChat = ConversationService.create(caller, "telegram", group);
            var ownChat = calleeHasOwnChat ? ConversationService.create(callee, "telegram", group).id : null;
            // As SubagentChildBootstrap.resolveChildConversation builds an agent_spawn callee's chat.
            var calleeChat = ConversationService.create(callee, callerChat.channelType, callerChat.peerId);
            calleeChat.parentConversation = callerChat;
            calleeChat.enabledToolNames = callerChat.enabledToolNames;
            calleeChat.fireTaskRunId = callerChat.fireTaskRunId;
            calleeChat.save();
            var run = new SubagentRun();
            run.parentAgent = caller;
            run.childAgent = callee;
            run.parentConversation = callerChat;
            run.childConversation = calleeChat;
            run.save();
            return new HandOff(callerChat.id, ownChat, calleeChat.id);
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return handOff;
    }

    /**
     * Runs the owner's group message to B and returns [the chat it landed in, the tag in [A's chat, the hand-off chat,
     * B's own chat, or the chat landed in when B had none]], read from inside the turn.
     */
    private List<Object> ownersGroupTurnOfTheCallee(String group, HandOff handOff) throws Exception {
        var turn = new CompletableFuture<List<Object>>();
        var unobserve = AgentRunner.observeRequestSavesForTest(id -> {
            try {
                // Process-global: it hears every turn in the JVM, so it keeps to B's.
                var agentOfChat = Tx.run(() -> JPA.em()
                        .createQuery("SELECT c.agent.id FROM Conversation c WHERE c.id = :id", Long.class)
                        .setParameter("id", id).getResultList());
                if (!agentOfChat.equals(List.of(agentId))) return;
                var own = handOff.ownChat() != null ? handOff.ownChat() : id;
                turn.complete(List.of(id, List.of(DangerousActionGate.ownerInitiatedIn(handOff.callerChat()),
                        DangerousActionGate.ownerInitiatedIn(handOff.calleeChat()),
                        DangerousActionGate.ownerInitiatedIn(own))));
            } catch (RuntimeException e) {
                turn.completeExceptionally(e);
            }
        });
        try {
            var sink = new ChannelTurnStopTest.RecordingSink();
            onVirtualThread(() -> DangerousActionGate.withOwnerInitiated(true, "telegram", group, () -> {
                AgentRunner.processInboundForAgentStreaming(Tx.run(() -> (Agent) Agent.findById(agentId)), "telegram",
                        group, "hello", _ -> sink, List.of(), "supergroup", false);
                return null;
            }));
            sink.awaitEnd();
        } finally {
            unobserve.run();
        }
        return turn.get(30, TimeUnit.SECONDS);
    }

    private Long conversation(String channel, String peerId) {
        var id = Tx.run(() -> ConversationService.create((Agent) Agent.findById(agentId), channel, peerId).id);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return id;
    }

    /** A turn on the synchronous path, as a hosted app's invoke and a subagent run it. */
    private Turn syncTurn(String channel, String peerId) throws Exception {
        var conversationId = conversation(channel, peerId);
        onVirtualThread(() -> {
            var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
            var conversation = Tx.run(() -> ConversationService.findById(conversationId));
            AgentRunner.run(agent, conversation, "hello");
        });
        return lastTurn();
    }

    /** A turn on the streaming path, as a channel's inbound dispatch runs it for its sender. */
    private Turn streamedTurn(String channel, String peerId, boolean ownerInitiated) throws Exception {
        var conversationId = conversation(channel, peerId);
        onVirtualThread(() -> OwnerTagFixture.inChat(ownerInitiated, conversationId, () -> {
            stream(conversationId, channel, peerId, "hello");
            return null;
        }));
        return lastTurn();
    }

    private void stream(Long conversationId, String channel, String peerId, String text) {
        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        var done = new CountDownLatch(1);
        var failure = new AtomicReference<Exception>();
        var cb = new AgentRunner.StreamingCallbacks(
                _ -> {}, _ -> {}, _ -> {}, _ -> {}, _ -> {},
                _ -> done.countDown(),
                e -> { failure.set(e); done.countDown(); },
                done::countDown);
        AgentRunner.runStreaming(agent, conversationId, channel, peerId, text, new AtomicBoolean(false), cb, null);
        try {
            assertTrue(done.await(30, TimeUnit.SECONDS), "the turn answers within 30s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        assertNull(failure.get(), "the turn did not fail");
    }

    /** A committed task with {@code origin} recorded and nothing else, as one made before JF-148 reads. */
    private Long newTask(String origin) {
        var taskId = Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agentId);
            task.name = "jf148-" + origin;
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.RUNNING;
            task.nextRunAt = Instant.now();
            task.originChannel = origin;
            task.save();
            return task.id;
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return taskId;
    }

    /** A task the agent's task_manager created on a {@code channel} turn in {@code peerId}, the way a chat asks for one. */
    private Long taskMadeOn(String channel, String peerId, boolean ownerInitiated, String name) throws Exception {
        var conversationId = conversation(channel, peerId);
        var reply = new AtomicReference<String>();
        onVirtualThread(() -> {
            var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
            reply.set(OwnerTagFixture.inChat(ownerInitiated, conversationId, () -> ToolContext.withConversation(
                    conversationId, () -> new TaskTool().execute("""
                            {"action":"createTask","name":"%s","description":"Summarize the day.","schedule":"30m"}"""
                            .formatted(name), agent))));
        });
        assertTrue(reply.get().startsWith("Task '"), "the task was created: " + reply.get());
        return Tx.run(() -> ((Task) Task.find("name = ?1", name).first()).id);
    }

    /** One fire of {@code taskId}, run the way TaskExecutor runs one. */
    private Turn fireTask(Long taskId) throws Exception {
        var before = requests.get();
        var taskRunId = Tx.run(() -> {
            var run = new TaskRun();
            run.task = Task.findById(taskId);
            run.startedAt = Instant.now();
            run.save();
            return run.id;
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        onVirtualThread(() -> {
            var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
            var run = Tx.run(() -> (TaskRun) TaskRun.findById(taskRunId));
            AgentRunner.runForTask(agent, "Summarize the day.", new TaskRunSink(run), null, "jf148-fire", null, null);
        });
        assertEquals(before + 1, requests.get(), "the fire made one model call");
        return lastTurn();
    }

    /**
     * Telegram messages sent while another turn holds their conversation, one per {@code senders} entry (whether
     * the owner sent it), so they are queued, then drained the way a finishing turn drains them: on a thread that
     * inherits nothing from any sender's.
     */
    private Turn drainedTurn(boolean... senders) throws Exception {
        var peerId = "4242";
        var conversationId = conversation("telegram", peerId);
        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        long held = ConversationQueue.tryAcquireOwnership(conversationId,
                new ConversationQueue.QueuedMessage("running turn", "telegram", peerId, agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, held, "the running turn holds the conversation");
        try {
            for (var owner : senders) {
                onVirtualThread(() -> OwnerTagFixture.inChat(owner, conversationId, () -> {
                    stream(conversationId, "telegram", peerId, owner ? "mine" : "theirs");
                    return null;
                }));
            }
            assertEquals(0, requests.get(), "the messages were queued, not run");

            var drained = ConversationQueue.drain(conversationId, held);
            assertEquals(senders.length, drained.size(), "every message waits behind the turn, in one drain");
            QueueDrainOrchestrator.runOwned(conversationId, held, drained);
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, requests.get(), "the drained messages ran one turn"));
            // The drained run releases the conversation once its own end finds nothing more queued.
            AwaitFixture.awaitIdle(conversationId);
            return lastTurn();
        } finally {
            ConversationQueue.releaseOwnership(conversationId);
        }
    }

    /**
     * The turn a finished piece of background work wakes in Telegram chat 4242, recorded as the owner's or not, on a
     * thread that inherits no tag, as a completion runs.
     */
    private Turn wokenTurn(boolean ownerInitiated) throws Exception {
        var conversationId = conversation("telegram", "4242");
        var notice = Tx.run(() -> BackgroundCompletion.post(Conversation.findById(conversationId),
                "[subagent result] The check finished.", SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE, "{}").id);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        onVirtualThread(() -> BackgroundCompletion.wake(Tx.run(() -> (Agent) Agent.findById(agentId)),
                Tx.run(() -> (Conversation) Conversation.findById(conversationId)), notice,
                ownerInitiated));
        AwaitFixture.await().untilAsserted(() -> assertEquals(1, requests.get(), "the woken turn called the model"));
        return lastTurn();
    }

    private void fire(Set<String> allowedTools) throws Exception {
        onVirtualThread(() -> {
            var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
            AgentRunner.runForTask(agent, "Summarize the day.", new AgentExecutionSinkTest.Recorder(),
                    allowedTools, "fenced-task", null, null);
        });
    }

    /** The tool names in the last request's Tool Catalog section. */
    private Set<String> catalogTools() {
        var prompt = systemPrompt.get();
        int start = prompt.indexOf("## Tool Catalog");
        assertTrue(start >= 0, "the prompt must carry a Tool Catalog section for this check to mean anything");
        int end = prompt.indexOf("\n## ", start + 1);
        var names = new TreeSet<String>();
        var rows = CATALOG_ROW.matcher(prompt.substring(start, end < 0 ? prompt.length() : end));
        while (rows.find()) names.add(rows.group(1));
        return names;
    }

    /** The skill names in the last request's available-skills list. */
    private Set<String> skillNames() {
        var prompt = systemPrompt.get();
        int start = prompt.indexOf("<available_skills>");
        assertTrue(start >= 0, "the prompt must list skills for this check to mean anything");
        var names = new TreeSet<String>();
        var rows = SKILL_NAME.matcher(prompt.substring(start, prompt.indexOf("</available_skills>", start)));
        while (rows.find()) names.add(rows.group(1));
        return names;
    }

    // A fire and a subagent turn run on their own threads with no ambient transaction; the test thread holds one.
    private static void onVirtualThread(ThrowingRunnable body) throws Exception {
        var error = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                body.run();
            } catch (Exception e) {
                error.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "the turn should complete within 30s");
        if (error.get() != null) throw error.get();
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
