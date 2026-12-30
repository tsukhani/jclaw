import agents.CompressionPipeline;
import agents.ResultRoom;
import agents.ToolRegistry;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import models.Agent;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.compression.ContentHash;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JCLAW-465 (core): the compression pipeline's routing and guards. Exercises
 * the pure {@code compressMessages} seam — TOOL-role JSON, CODE and TEXT/LOG
 * above the token floor are compressed; everything else passes through untouched.
 */
class CompressionPipelineTest extends UnitTest {

    private static final String MODEL = "gpt-4o"; // OpenAI → matched encoding

    private static String bigJsonArray() {
        return IntStream.range(0, 500)
                .mapToObj(i -> "{\"id\":" + i + ",\"title\":\"Result number " + i
                        + " with a fairly long descriptive title that repeats\"}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    @Test
    void compressesLargeJsonToolMessage() {
        var original = ChatMessage.toolResult("call_1", "web_search", bigJsonArray());
        var out = CompressionPipeline.compressMessages(List.of(original), MODEL, 250);

        assertEquals(1, out.size());
        var compressed = out.getFirst();
        assertNotSame(original, compressed, "tool message should have been compressed");
        assertEquals("tool", compressed.role());
        assertTrue(((String) compressed.content()).length() < bigJsonArray().length() / 2,
                "compressed content should be much shorter");
        assertTrue(((String) compressed.content()).contains("items elided"));
    }

    @Test
    void compressedJsonCarriesCcrRetrieveHandle() {
        // The compressed message must end with a ccr_retrieve handle keyed by
        // the hash of the ORIGINAL content, so the LLM can recover the elided data.
        var json = bigJsonArray();
        var original = ChatMessage.toolResult("call_1", "web_search", json);
        var out = CompressionPipeline.compressMessages(List.of(original), MODEL, 250);
        var content = (String) out.getFirst().content();
        assertTrue(content.contains("ccr_retrieve(\"" + ContentHash.handle(json) + "\")"),
                "expected a ccr_retrieve handle in: " + content);
    }

    @Test
    void compressesStatusPrefixedJsonToolResult() {
        // The jclaw_api smoke-test case: a tool result of "HTTP 200\n" + big JSON.
        var body = IntStream.range(0, 300)
                .mapToObj(i -> "{\"id\":" + i + ",\"channelType\":\"web\",\"peerId\":\"admin" + i + "\"}")
                .collect(Collectors.joining(",", "HTTP 200\n[", "]"));
        var original = ChatMessage.toolResult("call_1", "jclaw_api", body);

        var out = CompressionPipeline.compressMessages(List.of(original), MODEL, 250);
        var content = (String) out.getFirst().content();
        assertTrue(content.startsWith("HTTP 200\n"), "prefix preserved through the pipeline");
        assertTrue(content.contains("items elided"), "array elided");
        assertTrue(content.contains("ccr_retrieve(\"" + ContentHash.handle(body) + "\")"),
                "ccr handle keyed by the full original");
    }

    @Test
    void neverCompressesCcrRetrieveOutput() {
        // ccr_retrieve un-compresses; recompressing its (large JSON) output
        // would loop the LLM back to the elided view it was escaping.
        var msg = ChatMessage.toolResult("call_1", "ccr_retrieve", bigJsonArray());
        var out = CompressionPipeline.compressMessages(List.of(msg), MODEL, 250);
        assertSame(msg, out.getFirst(), "ccr_retrieve output must pass through uncompressed");
    }

    @Test
    void leavesNonToolRolesUntouched() {
        // Same big JSON, but as a USER turn — never compressed.
        var user = ChatMessage.user(bigJsonArray());
        var out = CompressionPipeline.compressMessages(List.of(user), MODEL, 250);
        assertSame(user, out.getFirst(), "user message must never be compressed");
    }

    @Test
    void skipsToolMessagesBelowMinTokens() {
        var small = ChatMessage.toolResult("call_2", "ping", "{\"ok\":true,\"n\":1}");
        var out = CompressionPipeline.compressMessages(List.of(small), MODEL, 250);
        assertSame(small, out.getFirst(), "below the token floor — left as-is");
    }

    @Test
    void compressesTextToolContent() {
        // JCLAW-464: TEXT/LOG now route to the statistical TextCompressor.
        var text = "The build step finished without issues. ".repeat(60);
        var msg = ChatMessage.toolResult("call_3", "shell", text);
        var out = CompressionPipeline.compressMessages(List.of(msg), MODEL, 250);
        var compressed = out.getFirst();
        assertNotSame(msg, compressed, "repetitive TEXT should be compressed");
        assertTrue(((String) compressed.content()).contains(
                "ccr_retrieve(\"" + ContentHash.handle(text) + "\")"), "ccr handle present");
    }

    @Test
    void compressesCodeToolContent() {
        // JCLAW-463: CODE is now routed to the CodeCompressor (it passed through
        // untouched in the JSON-only MVP).
        var sb = new StringBuilder("package demo;\n\nimport java.util.List;\n\npublic class Service {\n");
        IntStream.range(0, 8).forEach(i -> {
            sb.append("    public int compute").append(i).append("(int a, int b) {\n");
            IntStream.range(0, 10)
                    .forEach(j -> sb.append("        int temp").append(j).append(" = a * ").append(j).append(" + b;\n"));
            sb.append("        return a + b;\n    }\n");
        });
        sb.append("}\n");
        var original = ChatMessage.toolResult("call_c", "read_file", sb.toString());

        var out = CompressionPipeline.compressMessages(List.of(original), MODEL, 250);
        var compressed = out.getFirst();
        assertNotSame(original, compressed, "code tool output should be compressed");
        var content = (String) compressed.content();
        assertTrue(content.contains("public class Service"), "signature preserved: " + content);
        assertTrue(content.contains("ccr_retrieve(\"" + ContentHash.handle(sb.toString()) + "\")"),
                "ccr handle present");
    }

    // ---- the loop's list already holds the prepare step's compressed copy ----

    private static void assertASecondPassChangesNothing(String original) {
        var firstPass = CompressionPipeline.compressMessages(
                List.of(ChatMessage.toolResult("c1", "read_file", original)), MODEL, 250);
        var compressed = (String) firstPass.getFirst().content();
        assertTrue(compressed.endsWith("ccr_retrieve(\"" + ContentHash.handle(original) + "\") for the full original]"),
                "the first pass must leave the original's handle: " + compressed);

        var secondPass = CompressionPipeline.compressMessages(firstPass, MODEL, 250);

        assertEquals(compressed, secondPass.getFirst().content());
    }

    private static String javaListing() {
        var sb = new StringBuilder("package demo;\n\nimport java.util.List;\n\npublic class Service {\n");
        IntStream.range(0, 40).forEach(i -> {
            sb.append("    public int compute").append(i).append("(int a, int b) {\n");
            IntStream.range(0, 10)
                    .forEach(j -> sb.append("        int temp").append(j).append(" = a * ").append(j).append(" + b;\n"));
            sb.append("        return a + b;\n    }\n");
        });
        return sb.append("}\n").toString();
    }

    private static String csharpListing() {
        var sb = new StringBuilder("using System;\nusing System.Linq;\n\nnamespace Acme.Core\n{\n");
        IntStream.range(0, 40).forEach(i -> sb.append("    public class Service").append(i).append("\n    {\n")
                .append("        public int Compute(int a, int b)\n        {\n")
                .append("            return a + b;\n        }\n    }\n\n"));
        return sb.append("}\n").toString();
    }

    @Test
    void aSecondPassLeavesCompressedJsonAlone() {
        assertASecondPassChangesNothing(bigJsonArray());
    }

    @Test
    void aSecondPassLeavesCompressedJavaAlone() {
        assertASecondPassChangesNothing(javaListing());
    }

    @Test
    void aSecondPassLeavesCompressedCSharpAlone() {
        assertASecondPassChangesNothing(csharpListing());
    }

    private static String prose() {
        var sb = new StringBuilder();
        IntStream.range(0, 200).forEach(i -> sb.append("Sentence number ").append(i)
                .append(" explains something quite different about topic ").append(i % 17).append(" in plain words.\n"));
        return sb.toString();
    }

    @Test
    void aSecondPassLeavesCompressedTextAlone() {
        assertASecondPassChangesNothing(prose());
    }

    @Test
    void aSecondPassLeavesCompressedLogsAlone() {
        var sb = new StringBuilder();
        IntStream.range(0, 200)
                .forEach(i -> sb.append("2026-01-01 12:00:").append(i % 60).append(" INFO worker-").append(i % 7)
                        .append(" finished job ").append(i).append(" after ").append(i * 3).append(" ms\n"));
        assertASecondPassChangesNothing(sb.toString());
    }

    @Test
    void aResultCarryingACopyOfTheMarkerIsStillCompressed() {
        var midway = "[compressed \u2014 call ccr_retrieve(\"0123456789abcdef\") for the full original]\n" + prose();
        var badHandle = prose() + "[compressed \u2014 call ccr_retrieve(\"not-a-handle\") for the full original]";
        var forged = prose() + "\n[compressed \u2014 call ccr_retrieve(\"0123456789abcdef\") for the full original]";

        for (var body : List.of(midway, badHandle, forged)) {
            var out = CompressionPipeline.compressMessages(
                    List.of(ChatMessage.toolResult("c1", "read_file", body)), MODEL, 250);
            var content = (String) out.getFirst().content();
            assertTrue(content.endsWith("ccr_retrieve(\"" + ContentHash.handle(body) + "\") for the full original]"),
                    content);
        }
    }

    @Test
    void aFencedDocumentKeepsItsProseThroughThePipeline() {
        var sb = new StringBuilder();
        IntStream.range(0, 60).forEach(i -> sb.append("Section ").append(i)
                .append(" explains why the worker retries topic ").append(i % 7)
                .append(" twice before it gives up.\n\n```python\nfrom settings import load\ndef step").append(i)
                .append("():\n    return load()\n```\n\n"));
        var document = sb.append("The review code for this design is 7110.\n").toString();

        var out = CompressionPipeline.compressMessages(
                List.of(ChatMessage.toolResult("c1", "read_file", document)), MODEL, 250);

        assertEquals(document, out.getFirst().content());
    }

    @Test
    void anEndlessModifierRunDoesNotStopTheTurn() {
        var page = "A fetched page.\npublic " + "final ".repeat(8_333) + "x\nThe end of the page.\n";
        var result = ChatMessage.toolResult("c1", "web_fetch", page);

        var out = CompressionPipeline.compressMessages(List.of(result), MODEL, 250);

        assertEquals("A fetched page.\n[\u2026 summarized \u2014 2 more lines/sentences]\n"
                + "[compressed \u2014 call ccr_retrieve(\"" + ContentHash.handle(page) + "\") for the full original]",
                out.getFirst().content());
    }

    // ---- first view: a result the model has not read yet stays whole ----

    private static final int FIRST_VIEW_CAP = 6_000;

    /** About 2,000 tokens: above the floor, under the first-view cap. */
    private static String mediumJsonArray() {
        return IntStream.range(0, 100)
                .mapToObj(i -> "{\"id\":" + i + ",\"title\":\"Result number " + i
                        + " with a fairly long descriptive title that repeats\"}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static ChatMessage call(String id, String tool, String args) {
        return ChatMessage.assistant("", List.of(new ToolCall(id, "function", new FunctionCall(tool, args))));
    }

    @Test
    void leavesAResultTheModelHasNotSeenWhole() {
        var msgs = List.of(ChatMessage.user("find it"), call("c1", "web_search", "{}"),
                ChatMessage.toolResult("c1", "web_search", mediumJsonArray()));
        var out = CompressionPipeline.compressMessages(msgs, MODEL, 250, FIRST_VIEW_CAP);
        assertSame(msgs, out, "a result that follows the last assistant message has not been read yet");
    }

    @Test
    void compressesAResultOnceTheModelHasSeenIt() {
        var result = ChatMessage.toolResult("c1", "web_search", mediumJsonArray());
        var msgs = List.of(ChatMessage.user("find it"), call("c1", "web_search", "{}"), result,
                call("c2", "web_search", "{}"), ChatMessage.toolResult("c2", "web_search", "{\"ok\":true}"));
        var out = CompressionPipeline.compressMessages(msgs, MODEL, 250, FIRST_VIEW_CAP);
        assertNotSame(result, out.get(2), "a later assistant message means the model has read it");
        assertTrue(((String) out.get(2).content()).contains(
                "ccr_retrieve(\"" + ContentHash.handle(mediumJsonArray()) + "\")"), "ccr handle present");
    }

    @Test
    void compressesAnUnseenResultAboveTheFirstViewCap() {
        var result = ChatMessage.toolResult("c1", "web_search", bigJsonArray());
        var out = CompressionPipeline.compressMessages(
                List.of(call("c1", "web_search", "{}"), result), MODEL, 250, FIRST_VIEW_CAP);
        assertNotSame(result, out.get(1), "an unseen result above the cap is compressed straight away");
    }

    @Test
    void aFirstViewCapOfZeroCompressesUnseenResults() {
        var result = ChatMessage.toolResult("c1", "web_search", mediumJsonArray());
        var out = CompressionPipeline.compressMessages(
                List.of(call("c1", "web_search", "{}"), result), MODEL, 250, 0);
        assertNotSame(result, out.get(1), "0 turns the first-view rule off");
    }

    // ---- a round of a turn: read results stay whole while the request has room, then go together ----

    /** One character is one token, so a test can put the limit exactly where it wants it. */
    private static int chars(ChatMessage m) {
        return m.content() instanceof String s ? s.length() : 0;
    }

    private static ResultRoom room(int limit, int step) {
        return new ResultRoom(0, limit, step, CompressionPipelineTest::chars);
    }

    private static int size(List<ChatMessage> messages) {
        return messages.stream().mapToInt(CompressionPipelineTest::chars).sum();
    }

    /** A turn's messages after {@code rounds} tool rounds, each with a result of its own. */
    private static List<ChatMessage> turn(int rounds) {
        var out = new ArrayList<ChatMessage>();
        out.add(ChatMessage.user("find it"));
        IntStream.range(0, rounds).forEach(r -> {
            out.add(call("c" + r, "web_search", "{}"));
            out.add(ChatMessage.toolResult("c" + r, "web_search", mediumJsonArray().replace("Result", "Round " + r)));
        });
        return out;
    }

    private static List<Boolean> shortened(List<ChatMessage> turn, List<ChatMessage> view) {
        return IntStream.range(0, turn.size()).filter(i -> "tool".equals(turn.get(i).role()))
                .mapToObj(i -> !turn.get(i).content().equals(view.get(i).content())).toList();
    }

    @Test
    void readResultsStayWholeInARequestOfExactlyTheLimit() {
        var turn = turn(3);
        assertSame(turn, CompressionPipeline.compressMessages(turn, MODEL, 250, FIRST_VIEW_CAP, room(size(turn), 1)));
    }

    @Test
    void aRequestOneTokenPastTheLimitShortensEveryReadResultAndLeavesTheUnreadOneWhole() {
        var turn = turn(3);
        var view = CompressionPipeline.compressMessages(turn, MODEL, 250, FIRST_VIEW_CAP, room(size(turn) - 1, 1));
        assertEquals(List.of(true, true, false), shortened(turn, view));
    }

    @Test
    void theToolDefinitionsCountTowardTheLimit() {
        var turn = turn(3);
        var room = new ResultRoom(1, size(turn), 1, CompressionPipelineTest::chars);
        assertEquals(List.of(true, true, false), shortened(turn,
                CompressionPipeline.compressMessages(turn, MODEL, 250, FIRST_VIEW_CAP, room)));
    }

    @Test
    void eachRoundRepeatsTheEarlierOnesAndShortensAgainOnlyOnceTheRequestHasGrownByTheStep() {
        int one = size(turn(1));
        var room = room(one * 5 / 2, one * 7 / 2); // two and a half results, then three and a half more
        var views = IntStream.rangeClosed(1, 12)
                .mapToObj(r -> CompressionPipeline.compressMessages(turn(r), MODEL, 250, FIRST_VIEW_CAP, room)).toList();

        var rewrote = IntStream.range(1, views.size()).filter(r -> {
            var before = views.get(r - 1).stream().map(ChatMessage::content).toList();
            var now = views.get(r).stream().map(ChatMessage::content).toList();
            return !before.equals(now.subList(0, before.size()));
        }).map(r -> r + 1).boxed().toList();
        assertEquals(List.of(3, 7, 11), rewrote, "the rounds whose request changes what the one before it sent");
        assertEquals(List.of(true, true, false), shortened(turn(3), views.get(2)));
        assertEquals(List.of(true, true, false, false, false, false), shortened(turn(6), views.get(5)));
        assertEquals(List.of(true, true, true, true, true, true, false), shortened(turn(7), views.get(6)));
    }

    @Test
    void aResultThatGetsNoShorterDoesNotMakeTheNextOneWaitForTheStep() {
        var shortFields = IntStream.range(0, 200).mapToObj(i -> "\"key" + i + "\":" + i)
                .collect(Collectors.joining(",", "{", "}"));
        var turn = new ArrayList<>(List.of(ChatMessage.user("find it"), call("c0", "web_search", "{}"),
                ChatMessage.toolResult("c0", "web_search", shortFields)));
        turn.addAll(turn(2).subList(1, 5));
        assertSame(turn.get(2), CompressionPipeline.compressMessages(turn, MODEL, 250).get(2),
                "the fixture must be a result compression leaves alone");

        var view = CompressionPipeline.compressMessages(turn, MODEL, 250, FIRST_VIEW_CAP, room(1, 1_000_000));
        assertEquals(List.of(false, true, false), shortened(turn, view));
    }

    @Test
    void aResultAboveTheFirstViewCapIsShortenedUnreadHoweverMuchRoomIsLeft() {
        var turn = List.of(call("c1", "web_search", "{}"), ChatMessage.toolResult("c1", "web_search", bigJsonArray()));
        assertEquals(List.of(true), shortened(turn,
                CompressionPipeline.compressMessages(turn, MODEL, 250, FIRST_VIEW_CAP, room(Integer.MAX_VALUE, 1))));
    }

    // ---- verbatim: a call whose tool declares its result a catalog is never compressed ----

    /** Declares its result verbatim only for the {@code list} mode, the way an MCP server handle does. */
    private static final class CatalogStub implements ToolRegistry.Tool {
        @Override public String name() { return "catalog_stub"; }
        @Override public String description() { return "stub"; }
        @Override public Map<String, Object> parameters() { return Map.of("type", "object"); }
        @Override public String execute(String argsJson, Agent agent) { return ""; }
        @Override public boolean verbatimResult(String argsJson) { return argsJson.contains("\"list\""); }
    }

    @Test
    void neverCompressesAResultItsToolDeclaresVerbatim() {
        ToolRegistryFixture.publishForTest(List.of(new CatalogStub()));
        try {
            var catalog = ChatMessage.toolResult("c1", "catalog_stub", mediumJsonArray());
            var data = ChatMessage.toolResult("c2", "catalog_stub", mediumJsonArray());
            var msgs = List.of(call("c1", "catalog_stub", "{\"mode\":\"list\"}"), catalog,
                    call("c2", "catalog_stub", "{\"mode\":\"call\"}"), data,
                    ChatMessage.assistant("done"));
            var out = CompressionPipeline.compressMessages(msgs, MODEL, 250, FIRST_VIEW_CAP);
            assertSame(catalog, out.get(1), "a catalog stays whole in every round, seen or not");
            assertNotSame(data, out.get(3), "the same tool's other calls are still compressed once seen");
        } finally {
            ToolRegistryFixture.release();
        }
    }

    /** About 6,500 tokens of instructions: paragraphs over the text compressor's 200-word block length. */
    private static String skillProse() {
        var sb = new StringBuilder();
        IntStream.range(0, 20).forEach(p -> {
            IntStream.range(0, 25).forEach(r -> sb.append("Rule ").append(p).append('.').append(r)
                    .append(": always confirm the argument named in step ").append(r).append(" before replying. "));
            sb.append("\n\n");
        });
        return sb.toString();
    }

    @Test
    void aSkillMdReadThroughFilesystemIsNeverCompressedButAnotherReadIs() throws Exception {
        var skill = ChatMessage.toolResult("c1", "filesystem", skillProse());
        var notes = ChatMessage.toolResult("c2", "filesystem", skillProse());
        var msgs = List.of(call("c1", "filesystem", "{\"action\":\"readFile\",\"path\":\"skills/abundent-api/SKILL.md\"}"),
                skill, call("c2", "filesystem", "{\"action\":\"readFile\",\"path\":\"notes/guide.md\"}"), notes,
                ChatMessage.assistant("done"));

        ToolRegistryFixture.withCanonicalTools(() -> {
            var out = CompressionPipeline.compressMessages(msgs, MODEL, 250, FIRST_VIEW_CAP);
            assertSame(skill, out.get(1), "a skill's instructions are sent whole in every round");
            assertNotSame(notes, out.get(3), "any other file read is compressed once seen");
        });
    }

    @Test
    void returnsSameListWhenNothingCompressed() {
        var msgs = List.of(ChatMessage.user("hello"), ChatMessage.assistant("hi"));
        var out = CompressionPipeline.compressMessages(msgs, MODEL, 250);
        assertSame(msgs, out, "no-op should return the original list instance");
    }
}
