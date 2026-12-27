import agents.ChecklistCloseout;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.LoadTestRunner;
import services.Tx;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JF-974: after a reply, the turn's model names the open checklist items the reply finished, and only those are
 * marked completed, never over a list stored since.
 */
class ChecklistCloseoutTest extends UnitTest {

    private static final String PROVIDER = "jf974-provider";
    private static final String MODEL = "jf974-model";
    private static final String REPLY = "## Six scenarios\n...\n## Confidence and gaps\n...";

    /** Conversation 113252's list as its turn ended: two done, one in progress, one pending. */
    private static final String LIST = """
            [{"content":"Define the scenario space","status":"completed","activeForm":"Defining the scenario space"},
             {"content":"Research forecasts","status":"completed","activeForm":"Researching forecasts"},
             {"content":"Synthesize and rank scenarios","status":"in_progress","activeForm":"Synthesizing"},
             {"content":"Document sources and gaps","status":"pending","activeForm":"Documenting sources"}]""";

    private final List<String> agentNames = new ArrayList<>();
    private final List<Runnable> cleanups = new ArrayList<>();
    private final List<String> judgeBodies = new CopyOnWriteArrayList<>();

    @AfterEach
    void teardown() {
        cleanups.forEach(Runnable::run);
        agentNames.forEach(name -> deleteDir(AgentService.workspacePath(name)));
    }

    @Test
    void theItemsTheReplyFinishedAreMarkedCompletedAndHandedToTheOpenViews() {
        var convo = conversationWithList(LIST, 1);
        var cues = cuesOf(convo);
        var asked = new ArrayList<List<ChatMessage>>();

        var closed = ChecklistCloseout.closeOut(request(convo), messages -> {
            asked.add(messages);
            return finishing(3, 4);
        });

        var expected = withStatuses("completed", "completed", "completed", "completed");
        assertEquals(expected, closed);
        assertEquals(expected, stored(convo));
        assertEquals(List.of(JsonParser.parseString("{\"type\":\"checklist\",\"items\":" + expected + "}")),
                cues.stream().map(JsonParser::parseString).toList());
        assertEquals(List.of(List.of(ChatMessage.system(ChecklistCloseout.SYSTEM_PROMPT), ChatMessage.user("""
                Checklist:
                1. [completed] Define the scenario space
                2. [completed] Research forecasts
                3. [in progress] Synthesize and rank scenarios
                4. [pending] Document sources and gaps

                Reply:
                <reply>
                """ + REPLY + "\n</reply>"))), asked);
    }

    @Test
    void anItemTheReplyLeavesForLaterStaysOpen() {
        var convo = conversationWithList(LIST, 1);

        ChecklistCloseout.closeOut(request(convo), _ -> finishing(3));

        assertEquals(withStatuses("completed", "completed", "completed", "pending"), stored(convo));
    }

    @Test
    void anAnswerNamingNoOpenItemLeavesTheListAsItWas() {
        for (var answer : new String[] {"{\"finished\": []}", finishing(0, 1, 2, 5), "Items 3 and 4.",
                "{\"finished\": \"3\"}", null}) {
            var convo = conversationWithList(LIST, 1);
            var before = Tx.run(() -> ConversationService.findById(convo.id).checklistUpdatedAt);
            var cues = cuesOf(convo);

            assertNull(ChecklistCloseout.closeOut(request(convo), _ -> answer), "answer " + answer);

            assertEquals(JsonParser.parseString(LIST), stored(convo), "answer " + answer);
            assertEquals(before, Tx.run(() -> ConversationService.findById(convo.id).checklistUpdatedAt), "answer " + answer);
            assertEquals(List.of(), cues, "answer " + answer);
        }
    }

    @Test
    void theItemsAnAnswerNamesCountOnlyForOpenItemsInRange() {
        var items = JsonParser.parseString(LIST).getAsJsonArray();

        assertEquals(List.of(3, 4), List.copyOf(ChecklistCloseout.finished(
                "{\"finished\": [" + quoted("4") + ", " + quoted("\"3\"") + ", " + quoted("2") + ", " + quoted("0") + ", "
                        + quoted("5") + ", " + quoted("3") + "]}", items)));
        assertEquals(List.of(4), List.copyOf(ChecklistCloseout.finished("Done.\n```json\n" + finishing(4) + "\n```", items)));
        assertEquals(List.of(), List.copyOf(ChecklistCloseout.finished(
                "{\"finished\": [" + quoted("3.5") + ", " + quoted("-3") + ", " + quoted("true") + "]}", items)));
    }

    @Test
    void anItemNamedWithoutTheWordsThatFinishItIsNotCounted() {
        var items = JsonParser.parseString(LIST).getAsJsonArray();

        for (var answer : new String[] {"{\"finished\": [3, 4]}", "{\"finished\": [{\"item\": 3}]}",
                "{\"finished\": [{\"item\": 3, \"quote\": \"  \"}]}", "{\"finished\": [{\"item\": 3, \"quote\": 7}]}",
                "{\"finished\": [{\"item\": 3, \"quote\": null}]}", "{\"finished\": [{\"quote\": \"## Six scenarios\"}]}"}) {
            assertEquals(List.of(), List.copyOf(ChecklistCloseout.finished(answer, items)), "answer " + answer);
        }
        assertEquals(List.of(4), List.copyOf(ChecklistCloseout.finished(
                "{\"finished\": [{\"item\": 3}, " + quoted("4") + "]}", items)));
    }

    @Test
    void theAnswerThePromptShowsIsOneTheCloseOutReads() {
        var example = Pattern.compile("\\{\"finished\": \\[\\{.*?}]}").matcher(ChecklistCloseout.SYSTEM_PROMPT);
        assertTrue(example.find(), ChecklistCloseout.SYSTEM_PROMPT);

        assertEquals(List.of(3), List.copyOf(ChecklistCloseout.finished(example.group(),
                JsonParser.parseString(LIST).getAsJsonArray())));
    }

    @Test
    void aListStoredAfterTheCloseOutReadItIsKept() {
        var convo = conversationWithList(LIST, 1);
        var cues = cuesOf(convo);
        var newer = "[{\"content\":\"Answer the follow-up\",\"status\":\"in_progress\",\"activeForm\":\"Answering\"}]";

        var closed = ChecklistCloseout.closeOut(request(convo), _ -> {
            Tx.run(() -> {
                var c = ConversationService.findById(convo.id);
                c.checklist = newer;
                c.checklistUpdatedAt = c.checklistUpdatedAt.plusSeconds(5);
                c.save();
            });
            return finishing(3, 4);
        });

        assertNull(closed);
        assertEquals(JsonParser.parseString(newer), stored(convo));
        assertEquals(List.of(), cues);
    }

    @Test
    void aCloseOutIsDueOnlyForAnOpenListStoredSinceTheOperatorsNewestMessage() {
        assertNotNull(Tx.run(() -> ChecklistCloseout.request(agentOf(conversationWithList(LIST, 1)),
                conversationWithList(LIST, 1).id, REPLY)), "an open list stored after the question");
        var before = conversationWithList(LIST, -1);
        assertNull(Tx.run(() -> ChecklistCloseout.request(agentOf(before), before.id, REPLY)),
                "an open list stored before the question");
        var done = conversationWithList(withStatuses("completed", "completed", "completed", "completed").toString(), 1);
        assertNull(Tx.run(() -> ChecklistCloseout.request(agentOf(done), done.id, REPLY)), "a list with every item done");
        var none = conversationWithList(null, 1);
        assertNull(Tx.run(() -> ChecklistCloseout.request(agentOf(none), none.id, REPLY)), "no list");
    }

    @Test
    void aSubagentsResultAfterTheListLeavesTheCloseOutDue() {
        var convo = conversationWithList(LIST, 1);
        Tx.run(() -> {
            var row = ConversationService.appendUserMessage(ConversationService.findById(convo.id), "Subagent completed");
            row.messageKind = "subagent_announce";
            row.save();
        });

        var request = Tx.run(() -> ChecklistCloseout.request(agentOf(convo), convo.id, REPLY));

        assertNotNull(request);
        assertEquals(PROVIDER, request.providerName());
        assertEquals(MODEL, request.modelId());
        assertEquals(JsonParser.parseString(LIST), request.items());
        assertEquals(REPLY, request.reply());
    }

    @Test
    void subagentsAndLoadTestAgentsGetNoCloseOut() {
        assertTrue(ChecklistCloseout.eligible(agentOf(conversationWithList(LIST, 1))));
        var child = new Agent();
        child.name = "jf974-child";
        child.parentAgent = new Agent();
        assertFalse(ChecklistCloseout.eligible(child));
        for (var name : List.of(LoadTestRunner.LOADTEST_AGENT_NAME, LoadTestRunner.LOADTEST_TOOLS_AGENT_NAME)) {
            var agent = new Agent();
            agent.name = name;
            assertFalse(ChecklistCloseout.eligible(agent), name);
        }
    }

    @Test
    void aReplyOfUpTo48000CharactersGoesWholeAndALongerOneAsItsHeadAndTail() {
        var atCap = "a".repeat(48_000);
        assertEquals(atCap, ChecklistCloseout.capped(atCap));

        var half = 24_000;
        var over = "h".repeat(half) + "x" + "t".repeat(half);
        assertEquals("h".repeat(half) + "\n\n[1 characters left out]\n\n" + "t".repeat(half),
                ChecklistCloseout.capped(over));

        // An emoji astride the head's end goes whole into the part left out, never split into a lone surrogate.
        var astride = "h".repeat(half - 1) + "😀" + "t".repeat(half);
        assertEquals("h".repeat(half - 1) + "\n\n[2 characters left out]\n\n" + "t".repeat(half),
                ChecklistCloseout.capped(astride));
    }

    @Test
    void aWholeAnswerClosesTheListAndTheJudgeMayWriteUpTo16384Tokens() throws IOException {
        var convo = conversationWithList(LIST, 1);
        var judge = judgeAnswering(finishing(3), "stop", 0);

        var events = checklistEvents(() -> ChecklistCloseout.run(onJudge(request(convo), judge)));

        assertEquals(withStatuses("completed", "completed", "completed", "pending"), stored(convo));
        assertEquals(List.of("INFO Checklist close-out marked items [3] completed"), events);
        assertEquals(List.of(16_384), maxTokensSent());
    }

    @Test
    void anAnswerCutOffAtItsLimitLeavesTheListAndSaysSo() throws IOException {
        var convo = conversationWithList(LIST, 1);
        var cues = cuesOf(convo);
        var judge = judgeAnswering(
                "{\"finished\": [{\"item\": 3, \"quote\": \"## Six scenarios\"}, {\"item\": 4, \"quote\": \"## Conf",
                "length", 0);

        var events = checklistEvents(() -> ChecklistCloseout.run(onJudge(request(convo), judge)));

        assertEquals(JsonParser.parseString(LIST), stored(convo));
        assertEquals(List.of(), cues);
        assertEquals(List.of("WARN Checklist close-out answer ran past its 16384-token limit, so the list was left as"
                + " it was"), events);
    }

    @Test
    void anAnswerCutOffAfterItsObjectClosedStillClosesTheItemsItNames() throws IOException {
        var convo = conversationWithList(LIST, 1);
        var judge = judgeAnswering(finishing(3) + "\nItem 4 is not done, because the reply", "length", 0);

        var events = checklistEvents(() -> ChecklistCloseout.run(onJudge(request(convo), judge)));

        assertEquals(withStatuses("completed", "completed", "completed", "pending"), stored(convo));
        assertEquals(List.of("INFO Checklist close-out marked items [3] completed"), events);
    }

    @Test
    void theJudgeIsAskedForNoMoreThanItsModelsOwnOutputLimit() throws IOException {
        var judge = judgeServing("""
                [{"id":"unset","name":"Unset","contextWindow":100000,"maxTokens":0},
                 {"id":"small","name":"Small","contextWindow":100000,"maxTokens":8192},
                 {"id":"at-cap","name":"At cap","contextWindow":100000,"maxTokens":16384},
                 {"id":"past-cap","name":"Past cap","contextWindow":100000,"maxTokens":16385}]""", "{}", "stop");

        assertEquals(16_384, ChecklistCloseout.maxOutput(judge, "unset"));
        assertEquals(8_192, ChecklistCloseout.maxOutput(judge, "small"));
        assertEquals(16_384, ChecklistCloseout.maxOutput(judge, "at-cap"));
        assertEquals(16_384, ChecklistCloseout.maxOutput(judge, "past-cap"));
        assertEquals(16_384, ChecklistCloseout.maxOutput(judge, "not-listed"));
        assertEquals(16_384, ChecklistCloseout.maxOutput("jf1023-no-such-provider", "small"));
    }

    // ─── fixtures ────────────────────────────────────────────────────────────

    /** A provider whose one model answers every call with {@code content}, ended for {@code finishReason}. */
    private String judgeAnswering(String content, String finishReason, int modelMaxTokens) throws IOException {
        return judgeServing("[{\"id\":\"" + MODEL + "\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":"
                + modelMaxTokens + "}]", content, finishReason);
    }

    private String judgeServing(String models, String content, String finishReason) throws IOException {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", finishReason);
        var choices = new JsonArray();
        choices.add(choice);
        var completion = new JsonObject();
        completion.add("choices", choices);

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            judgeBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            LlmReplyFixture.send(exchange, completion.toString());
        });
        server.start();
        var name = "jf1023-judge-" + System.nanoTime();
        cleanups.add(() -> {
            server.stop(0);
            for (var key : List.of("baseUrl", "apiKey", "models")) ConfigService.delete("provider." + name + "." + key);
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(name));
        });
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models", models);
        ProviderRegistry.refresh();
        return name;
    }

    private static ChecklistCloseout.Request onJudge(ChecklistCloseout.Request request, String provider) {
        return new ChecklistCloseout.Request(request.conversationId(), request.agentName(), request.items(),
                request.storedAt(), request.reply(), provider, request.modelId(), null, request.channelType());
    }

    private static List<String> checklistEvents(Runnable body) {
        return EventLogger.captureForTest(body).stream()
                .filter(e -> "checklist".equals(e.category()))
                .map(e -> e.level() + " " + e.message())
                .toList();
    }

    private List<Integer> maxTokensSent() {
        return judgeBodies.stream()
                .map(body -> JsonParser.parseString(body).getAsJsonObject().get("max_tokens").getAsInt())
                .toList();
    }

    /** A conversation whose operator asked once, with {@code list} stored that many seconds after the question. */
    private Conversation conversationWithList(String list, int secondsAfterTheQuestion) {
        var name = "jf974-agent-" + System.nanoTime();
        agentNames.add(name);
        return Tx.run(() -> {
            var agent = AgentService.create(name, PROVIDER, MODEL);
            var convo = ConversationService.create(agent, "web", "jf974-peer-" + System.nanoTime());
            var question = ConversationService.appendUserMessage(convo, "Research the scenarios");
            convo.checklist = list;
            convo.checklistUpdatedAt = list == null ? null : question.createdAt.plusSeconds(secondsAfterTheQuestion);
            convo.save();
            return convo;
        });
    }

    private static Agent agentOf(Conversation convo) {
        return Tx.run(() -> (Agent) Agent.findById(convo.agent.id));
    }

    private static ChecklistCloseout.Request request(Conversation convo) {
        var request = Tx.run(() -> ChecklistCloseout.request(agentOf(convo), convo.id, REPLY));
        assertNotNull(request, "the fixture's list must be due a close-out");
        return request;
    }

    private static JsonArray withStatuses(String... statuses) {
        var items = JsonParser.parseString(LIST).getAsJsonArray();
        IntStream.range(0, statuses.length)
                .forEach(i -> items.get(i).getAsJsonObject().addProperty("status", statuses[i]));
        return items;
    }

    private static JsonArray stored(Conversation convo) {
        return JsonParser.parseString(Tx.run(() -> ConversationService.findById(convo.id).checklist)).getAsJsonArray();
    }

    private List<String> cuesOf(Conversation convo) {
        var cues = new CopyOnWriteArrayList<String>();
        cleanups.add(ConversationTurnStream.observeCuesForTest((id, json) -> {
            if (id.equals(convo.id)) cues.add(new String(json, StandardCharsets.UTF_8));
        }));
        return cues;
    }

    /** An answer naming {@code numbers} finished, each with words of the reply, as the prompt asks for. */
    private static String finishing(int... numbers) {
        return Arrays.stream(numbers).mapToObj(n -> quoted(Integer.toString(n)))
                .collect(Collectors.joining(", ", "{\"finished\": [", "]}"));
    }

    private static String quoted(String item) {
        return "{\"item\": " + item + ", \"quote\": \"## Six scenarios\"}";
    }

    private static void deleteDir(Path dir) {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException _) {
            // a leftover workspace only affects a later run of this class, under a new agent name
        }
    }
}
