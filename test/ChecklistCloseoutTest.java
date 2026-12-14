import agents.ChecklistCloseout;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import llm.LlmTypes.ChatMessage;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.ConversationTurnStream;
import services.LoadTestRunner;
import services.Tx;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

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
    void aReplyPastTheCapGoesAsItsHeadAndTail() {
        var atCap = "a".repeat(ChecklistCloseout.REPLY_CAP);
        assertEquals(atCap, ChecklistCloseout.capped(atCap));

        var half = ChecklistCloseout.REPLY_CAP / 2;
        var over = "h".repeat(half) + "x" + "t".repeat(half);
        assertEquals("h".repeat(half) + "\n\n[1 characters left out]\n\n" + "t".repeat(half),
                ChecklistCloseout.capped(over));

        // An emoji astride the head's end goes whole into the part left out, never split into a lone surrogate.
        var astride = "h".repeat(half - 1) + "😀" + "t".repeat(half);
        assertEquals("h".repeat(half - 1) + "\n\n[2 characters left out]\n\n" + "t".repeat(half),
                ChecklistCloseout.capped(astride));
    }

    // ─── fixtures ────────────────────────────────────────────────────────────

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
        for (int i = 0; i < statuses.length; i++) items.get(i).getAsJsonObject().addProperty("status", statuses[i]);
        return items;
    }

    private static JsonArray stored(Conversation convo) {
        return JsonParser.parseString(Tx.run(() -> ConversationService.findById(convo.id).checklist)).getAsJsonArray();
    }

    private List<String> cuesOf(Conversation convo) {
        var cues = new CopyOnWriteArrayList<String>();
        cleanups.add(ConversationTurnStream.observeCuesForTest((id, json) -> {
            if (id.equals(convo.id)) cues.add(new String(json, java.nio.charset.StandardCharsets.UTF_8));
        }));
        return cues;
    }

    /** An answer naming {@code numbers} finished, each with words of the reply, as the prompt asks for. */
    private static String finishing(int... numbers) {
        var entries = new ArrayList<String>();
        for (int n : numbers) entries.add(quoted(Integer.toString(n)));
        return "{\"finished\": [" + String.join(", ", entries) + "]}";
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
