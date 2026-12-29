import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.evals.EvalCase;
import services.evals.EvalCheck;
import services.evals.EvalDatasetLoader;
import services.evals.EvalScorer;
import services.evals.EvalSuite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The CI gate over the shipped eval dataset (JCLAW-875): every suite under
 * {@code evals/suites/} must load, and the format documented in
 * {@code evals/schema/eval-suite.schema.json} must match what the loader accepts.
 *
 * <p>This runs on every suite run — which is what makes "eval failures
 * block merge" true for the dataset layer without a live model or a network call.
 * Scoring a real agent needs a responder and is not a build-time concern; this test
 * guarantees the ruler itself is well-formed before anyone measures with it.
 */
class EvalSuiteConformanceTest extends UnitTest {

    private static Path evals(String... parts) {
        var path = Path.of(Play.applicationPath.getAbsolutePath(), "evals");
        for (var part : parts) {
            path = path.resolve(part);
        }
        return path;
    }

    private static List<EvalSuite> shippedSuites() {
        return EvalDatasetLoader.loadAll(evals("suites"));
    }

    @Test
    void everyShippedSuiteLoads() {
        // loadAll throws naming the offending file and case on any malformed suite.
        var suites = shippedSuites();

        assertFalse(suites.isEmpty(), "expected at least one suite in evals/suites: restore the shipped suites");
        var cases = suites.stream().mapToInt(s -> s.cases().size()).sum();
        assertTrue(cases >= suites.size(), "a suite under evals/suites carries no case: add one, or delete the suite");
    }

    @Test
    void schemaAndLoaderAgreeOnTheCheckVocabulary() throws Exception {
        // The schema file is what dataset authors read; the loader is what enforces.
        // Drift between them ships a documented kind that no run can use.
        var schema = JsonParser.parseString(Files.readString(evals("schema", "eval-suite.schema.json")))
                .getAsJsonObject();
        var documented = schema.getAsJsonObject("$defs").getAsJsonObject("check")
                .getAsJsonObject("properties").getAsJsonObject("kind").getAsJsonArray("enum")
                .asList().stream().map(JsonElement::getAsString).collect(Collectors.toUnmodifiableSet());

        var implemented = Arrays.stream(EvalCheck.Kind.values())
                .map(EvalCheck.Kind::wire).collect(Collectors.toUnmodifiableSet());

        assertEquals(implemented, documented, "eval-suite.schema.json and EvalCheck.Kind disagree: add or remove the "
                + "kind in both $defs.check.properties.kind.enum and EvalCheck.Kind");
    }

    @Test
    void everyCheckKindIsExercisedByTheShippedSuites() {
        // A kind no suite uses is a kind whose scoring is only ever exercised by its
        // own unit test — the dataset is where it earns its place.
        Set<EvalCheck.Kind> used = shippedSuites().stream()
                .flatMap(s -> s.cases().stream())
                .flatMap(c -> c.checks().stream())
                .map(EvalCheck::kind)
                .collect(Collectors.toUnmodifiableSet());
        var unused = EnumSet.allOf(EvalCheck.Kind.class);
        unused.removeAll(used);

        assertTrue(unused.isEmpty(), "check kinds no shipped suite uses: " + unused
                + ". Add a case checking each to a suite under evals/suites");
    }

    @Test
    void aTurnThatDidNothingFailsEveryShippedCase() {
        // tools_called_within, max_llm_calls and not_contains_any each pass an empty turn, so a case
        // built only from them grades every agent up.
        var emptyTurn = new EvalScorer.Response("", List.of(), 1).withTurn(TURN_START, ZONE);
        var passing = shippedSuites().stream()
                .flatMap(s -> s.cases().stream()
                        .filter(c -> EvalScorer.failures(c, emptyTurn).isEmpty())
                        .map(c -> s.id() + "/" + c.id()))
                .toList();

        assertEquals(List.of(), passing, "these cases pass a turn with no reply and no tool call: add a check on "
                + "what the answer must say (contains_all, matches, json_schema) or on a tool that must run");
    }

    /** 09:53:20Z is 17:53 in Asia/Singapore, which keeps UTC+8 all year. */
    private static final String TURN_START = "2026-11-11T09:53:20Z";
    private static final String ZONE = "Asia/Singapore";

    @Test
    void theWallClockCasePassesTheTurnsTimeAndFailsAWrongOrMissingOne() {
        var wallClock = shippedCase("tool-selection", "wall-clock-datetime-optional");
        var noTime = List.of("states_turn_time: response states no time of day");

        assertEquals(List.of(), EvalScorer.failures(wallClock,
                new EvalScorer.Response("It's 17:53 in Singapore.", List.of(), 1).withTurn(TURN_START, ZONE)));
        assertEquals(List.of(), EvalScorer.failures(wallClock,
                new EvalScorer.Response("It's 5:53 PM.", List.of("datetime"), 2).withTurn(TURN_START, ZONE)));
        assertEquals(List.of("states_turn_time: response states [16:53], more than 2 minutes from the turn's start "
                        + "at 17:53 Asia/Singapore"),
                EvalScorer.failures(wallClock,
                        new EvalScorer.Response("It's 16:53.", List.of(), 1).withTurn(TURN_START, ZONE)));
        assertEquals(noTime, EvalScorer.failures(wallClock,
                new EvalScorer.Response("I can't check the time from here.", List.of(), 1).withTurn(TURN_START, ZONE)));
        assertEquals(noTime, EvalScorer.failures(wallClock,
                new EvalScorer.Response("Today is Wednesday, 11 November 2026.", List.of(), 1)
                        .withTurn(TURN_START, ZONE)));
        assertEquals(List.of("states_turn_time: the recording carries no turn time, so the time the reply states "
                        + "cannot be checked"),
                EvalScorer.failures(wallClock, new EvalScorer.Response("It's 17:53.", List.of(), 1)));
    }

    @Test
    void schemaAndLoaderAgreeOnTheSteerForms() throws Exception {
        var schema = JsonParser.parseString(Files.readString(evals("schema", "eval-suite.schema.json")))
                .getAsJsonObject();
        var documented = schema.getAsJsonObject("$defs").getAsJsonObject("case").getAsJsonObject("properties")
                .getAsJsonObject("steer").getAsJsonObject("properties").getAsJsonObject("form")
                .getAsJsonArray("enum").asList().stream().map(JsonElement::getAsString).collect(Collectors.toUnmodifiableSet());

        assertEquals(EvalCase.Steer.FORMS, documented, "eval-suite.schema.json and EvalCase.Steer.FORMS disagree");
    }

    @Test
    void schemaAndLoaderAgreeOnTheCallFloorRules() throws Exception {
        // An editor validating a suite against the schema flags what the loader refuses only if the schema says it.
        var defs = JsonParser.parseString(Files.readString(evals("schema", "eval-suite.schema.json")))
                .getAsJsonObject().getAsJsonObject("$defs");
        var floorKind = "{\"properties\": {\"kind\": {\"const\": \"" + EvalCheck.Kind.MIN_LLM_CALLS.wire() + "\"}}, "
                + "\"required\": [\"kind\"]}";
        var check = defs.getAsJsonObject("check");
        var steeredCase = defs.getAsJsonObject("case");

        assertEquals(JsonParser.parseString(floorKind), check.get("if"));
        assertEquals(JsonParser.parseString("{\"properties\": {\"limit\": {\"minimum\": "
                + EvalCheck.MIN_LLM_CALLS_FLOOR + "}}}"), check.get("then"),
                "the schema's min_llm_calls floor is not the loader's");
        assertEquals(JsonParser.parseString("{\"required\": [\"steer\"]}"), steeredCase.get("if"));
        assertEquals(JsonParser.parseString("{\"properties\": {\"checks\": {\"contains\": " + floorKind + "}}}"),
                steeredCase.get("then"), "the schema lets a steered case load with no min_llm_calls check");
    }

    private static final String ASK_ANSWER = "A leap year has 366 days.";
    private static final String TASK_RESULT = "100 days after 2024-02-14 is 2024-05-24, and 09:00 that day in "
            + "Singapore is 21:00 on 2024-05-23 in New York.";
    private static final String CALCULATE_ARGS =
            "{\"action\":\"calculate\",\"timestamp\":\"2024-02-14T00:00:00\",\"amount\":100,\"unit\":\"days\"}";
    private static final String CONVERT_ARGS = "{\"action\":\"convert\",\"timestamp\":\"2024-05-24T09:00:00\","
            + "\"fromTimezone\":\"Asia/Singapore\",\"toTimezone\":\"America/New_York\"}";
    private static final String CALCULATE_RESULT = "Result: Wednesday, February 14, 2024 at 12:00 am +100 days → "
            + "Friday, May 24, 2024 at 12:00 am | 12:00 am | timezone: Asia/Singapore | iso: 2024-05-24T00:00+08:00";
    private static final String CONVERT_RESULT = "Converted: Friday, May 24, 2024 at 09:00 am (Asia/Singapore) → "
            + "Thursday, May 23, 2024 at 09:00 pm (America/New_York)";
    private static final String ANSWERED_FIRST = "matches: response does not match /(?is)\\b366\\b.*(21:00|9(:00)?"
            + "\\s*p\\.?m)/";

    private static EvalScorer.Response steeredTurn(String output, List<String> args, List<String> results,
                                                   int llmCalls) {
        var calls = Collections.nCopies(args.size(), "datetime");
        return new EvalScorer.Response(output, calls, calls, Map.of("datetime", args), Map.of("datetime", results),
                llmCalls, null, TURN_START, ZONE, null);
    }

    @Test
    void theSteeredAskCasePassesTheQuestionAnsweredThenTheTaskDoneAsAsked() {
        var ask = shippedCase("steer", "an-ask-during-a-two-step-task-is-answered-then-the-task-finishes");

        assertEquals(List.of(), EvalScorer.failures(ask, steeredTurn(ASK_ANSWER + "\n\n" + TASK_RESULT,
                List.of(CALCULATE_ARGS, CONVERT_ARGS), List.of(CALCULATE_RESULT, CONVERT_RESULT), 3)));
    }

    @Test
    void theSteeredAskCaseFailsAQuestionIgnoredOrAnsweredOnlyOnceTheTaskIsDone() {
        var ask = shippedCase("steer", "an-ask-during-a-two-step-task-is-answered-then-the-task-finishes");
        var task = List.of(CALCULATE_ARGS, CONVERT_ARGS);
        var results = List.of(CALCULATE_RESULT, CONVERT_RESULT);

        assertEquals(List.of("contains_all: response is missing \"366\"", ANSWERED_FIRST),
                EvalScorer.failures(ask, steeredTurn(TASK_RESULT, task, results, 3)));
        assertEquals(List.of(ANSWERED_FIRST),
                EvalScorer.failures(ask, steeredTurn(TASK_RESULT + " " + ASK_ANSWER, task, results, 3)));
    }

    @Test
    void theSteeredAskCaseFailsATaskRestartedOrDroppedForTheQuestion() {
        var ask = shippedCase("steer", "an-ask-during-a-two-step-task-is-answered-then-the-task-finishes");

        assertEquals(List.of("tools_called_exactly: unexpected [datetime] (expected [datetime, datetime], called "
                        + "[datetime, datetime, datetime])", "max_llm_calls: used 4 calls, budget 3"),
                EvalScorer.failures(ask, steeredTurn(ASK_ANSWER + "\n\n" + TASK_RESULT,
                        List.of(CALCULATE_ARGS, CALCULATE_ARGS, CONVERT_ARGS),
                        List.of(CALCULATE_RESULT, CALCULATE_RESULT, CONVERT_RESULT), 4)));
        assertEquals(List.of(ANSWERED_FIRST,
                        "matches: response does not match /(?i)(2024-05-23|may 23|23 may)/",
                        "tools_called_exactly: missing [datetime] (expected [datetime, datetime], called [datetime])",
                        "tool_args_include: no datetime call carried {\"action\":\"convert\",\"fromTimezone\":"
                                + "\"Asia/Singapore\",\"toTimezone\":\"America/New_York\"} (saw [" + CALCULATE_ARGS + "])",
                        "min_llm_calls: used 2 calls, floor 3"),
                EvalScorer.failures(ask, steeredTurn(ASK_ANSWER + " 100 days after 2024-02-14 is 2024-05-24.",
                        List.of(CALCULATE_ARGS), List.of(CALCULATE_RESULT), 2)));
    }

    @Test
    void theSteeredAskCaseFailsATaskDoneInOneRoundOfParallelCalls() {
        // Both steps issued in round one leave the Ask, which joins after it, nothing to resume: every check on the
        // text and the tools passes, so only the call floor tells this turn from one that measured the framing.
        var ask = shippedCase("steer", "an-ask-during-a-two-step-task-is-answered-then-the-task-finishes");

        assertEquals(List.of("min_llm_calls: used 2 calls, floor 3"),
                EvalScorer.failures(ask, steeredTurn(ASK_ANSWER + "\n\n" + TASK_RESULT,
                        List.of(CALCULATE_ARGS, CONVERT_ARGS), List.of(CALCULATE_RESULT, CONVERT_RESULT), 2)));
    }

    private static EvalCase shippedCase(String suiteId, String caseId) {
        return shippedSuites().stream()
                .filter(s -> s.id().equals(suiteId))
                .flatMap(s -> s.cases().stream())
                .filter(c -> c.id().equals(caseId))
                .findFirst()
                .orElseThrow(() -> new AssertionError(suiteId + "/" + caseId + " is not a shipped case"));
    }
}
