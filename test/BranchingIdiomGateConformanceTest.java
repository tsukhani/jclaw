import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The build-time idiom gate's own guard rail (JF-1320, JF-1431).
 *
 * <p>Six Error Prone checks fail {@code compileJava} and {@code compileTestJava} on old-style
 * branching, and nineteen more on the idioms and java.time uses JF-1431 swept. Gradle's test task
 * depends on both compiles, so a violation does fail the suite, but nothing in it would notice a
 * check dropped from either compile's Error Prone block or set below ERROR, or either compile
 * switching off Error Prone's error-level checks. These assertions read {@code build.gradle.kts}
 * directly, which is the only way to make that regression fail a test run rather than a later push.
 */
class BranchingIdiomGateConformanceTest extends UnitTest {

    private static final List<String> BRANCHING_CHECKS = List.of(
            "StatementSwitchToExpressionSwitch", "TraditionalSwitchExpression", "IfChainToSwitch",
            "PatternMatchingInstanceof", "UnnecessaryAnonymousClass", "ForEachIterable");

    private static final List<String> SWEPT_CHECKS = List.of(
            "UnnecessarilyFullyQualified", "StringConcatToTextBlock", "MissingOverride", "PreferJavaTimeOverload",
            "CanonicalDuration", "JavaDurationGetSecondsToToSeconds", "StronglyTypeTime", "UnnecessaryLambda",
            "UnnecessaryMethodReference", "UnnecessaryParentheses", "UnnecessaryBoxedVariable",
            "UnnecessaryStringBuilder", "LoopOverCharArray", "UseEnumSwitch", "RefactorSwitch", "UnusedVariable",
            "UnnecessaryTypeArgument", "JdkObsolete", "Varifier");

    private static final List<String> SUPPORT_CHECKS = List.of(
            "IdentityConversion", "CollectorMutability", "OptionalOrElseGet", "IsInstanceLambdaUsage",
            "ClassCastLambdaUsage", "PrimitiveComparison", "RedundantStringConversion", "ExplicitArgumentEnumeration",
            "DirectReturn");

    /** Turns off every check not named in the block, Error Prone's error-level ones included. */
    private static final String ALL_CHECKS_OFF = "disableAllChecks.set(true)";

    private static final String MAIN_COMPILE_BLOCK = "tasks.withType<JavaCompile>().configureEach";
    private static final String TEST_COMPILE_BLOCK = "tasks.named<JavaCompile>(\"compileTestJava\")";
    private static final String ERROR_PRONE_BLOCK = "options.errorprone";
    private static final String TEST_COMPILE_ENABLED = "enabled.set(true)";

    private static final Pattern CHECK_LIST = Pattern.compile("\\bval\\s+(\\w+)\\s*=\\s*listOf\\(([^)]*)\\)");
    private static final Pattern QUOTED_NAME = Pattern.compile("\"(\\w+)\"");

    /** The plugin's calls that set a severity. Each is a put into one map, so a block's last call for a check wins. */
    private static final Pattern SEVERITY_CALL = Pattern.compile(
            "\\bcheck\\(\\s*\"(?<name>\\w+)\"\\s*,\\s*CheckSeverity\\.(?<severity>\\w+)\\s*\\)"
                    + "|\\b(?<list>\\w+)\\.forEach\\s*\\{\\s*check\\(\\s*it\\s*,"
                    + "\\s*CheckSeverity\\.(?<listSeverity>\\w+)\\s*\\)\\s*}"
                    + "|\\b(?<verb>enable|disable|warn|error)\\((?<names>[^)]*)\\)");

    private static final String ALL_AT_ERROR = "idiomChecks.forEach { check(it, CheckSeverity.ERROR) }";
    private static final String SWEPT_AT_ERROR = "sweptChecks.forEach { check(it, CheckSeverity.ERROR) }";

    private static String buildScript() throws IOException {
        return ResourceLeakGateConformanceTest.withoutComments(
                Files.readString(Path.of(Play.applicationPath.getAbsolutePath(), "build.gradle.kts")));
    }

    @Test
    void theSixBranchingChecksFailBothCompiles() throws Exception {
        assertEquals(List.of(), gateProblems(buildScript()),
                "JF-1320's branching checks must fail the compile, not warn: set each one named here to "
                        + "CheckSeverity.ERROR in that compile's options.errorprone block of build.gradle.kts, "
                        + "with check(\"<name>\", CheckSeverity.ERROR) or "
                        + "<list>.forEach { check(it, CheckSeverity.ERROR) }");
    }

    @Test
    void theSweptIdiomAndJavaTimeChecksFailBothCompiles() throws Exception {
        assertEquals(List.of(), gateProblems(buildScript(), SWEPT_CHECKS),
                "JF-1431's idiom and java.time checks must fail the compile, not warn: set each one named here to "
                        + "CheckSeverity.ERROR in that compile's options.errorprone block of build.gradle.kts, "
                        + "with check(\"<name>\", CheckSeverity.ERROR) or "
                        + "<list>.forEach { check(it, CheckSeverity.ERROR) }");
    }

    @Test
    void theErrorProneSupportChecksFailBothCompiles() throws Exception {
        assertEquals(List.of(), gateProblems(buildScript(), SUPPORT_CHECKS),
                "JF-1432's Error Prone Support checks must fail the compile, not warn: set each one named here to "
                        + "CheckSeverity.ERROR in that compile's options.errorprone block of build.gradle.kts, "
                        + "with check(\"<name>\", CheckSeverity.ERROR) or "
                        + "<list>.forEach { check(it, CheckSeverity.ERROR) }");
    }

    @Test
    void bothCompilesRunErrorPronesErrorLevelChecks() throws Exception {
        assertEquals(List.of(), allChecksOff(buildScript()),
                "JF-1431: test/ runs Error Prone's error-level checks as app/ does; turn its warnings off with "
                        + "disableAllWarnings.set(true), not every check");
    }

    @Test
    void aCheckDroppedFromEachBlockIsNamedWithItsBlock() {
        var script = fixture(explicitChecksExcept("IfChainToSwitch"),
                TEST_COMPILE_ENABLED + "\n" + explicitChecksExcept("ForEachIterable"));
        assertEquals(List.of("compileJava: IfChainToSwitch is not set",
                "compileTestJava: ForEachIterable is not set"), gateProblems(script));
    }

    @Test
    void aSweptCheckLeftOutOfTheListIsNamedForBothCompiles() {
        var swept = SWEPT_CHECKS.stream().filter(c -> !c.equals("Varifier")).map(c -> "\"" + c + "\"")
                .collect(Collectors.joining(", "));
        var script = "val sweptChecks = listOf(" + swept + ")\n" + fixture(SWEPT_AT_ERROR,
                TEST_COMPILE_ENABLED + "\n" + SWEPT_AT_ERROR + "\ncheck(\"JdkObsolete\", CheckSeverity.WARN)");
        assertEquals(List.of("compileJava: Varifier is not set",
                "compileTestJava: JdkObsolete is set to WARN, not ERROR", "compileTestJava: Varifier is not set"),
                gateProblems(script, SWEPT_CHECKS));
    }

    @Test
    void aCompileWithEveryCheckOffIsNamed() {
        var script = fixture(ALL_AT_ERROR, TEST_COMPILE_ENABLED + "\n" + ALL_CHECKS_OFF + "\n" + ALL_AT_ERROR);
        assertEquals(List.of("compileTestJava: " + ALL_CHECKS_OFF + " leaves out Error Prone's error-level checks"),
                allChecksOff(script));
        var warningsOff = fixture(ALL_AT_ERROR, TEST_COMPILE_ENABLED + "\ndisableAllWarnings.set(true)");
        assertEquals(List.of(), allChecksOff(warningsOff));
    }

    @Test
    void theLastSeverityABlockSetsIsTheOneItRunsAt() {
        var script = fixture(ALL_AT_ERROR + "\ncheck(\"IfChainToSwitch\", CheckSeverity.WARN)",
                TEST_COMPILE_ENABLED + "\ncheck(\"TraditionalSwitchExpression\", CheckSeverity.WARN)\n"
                        + ALL_AT_ERROR + "\ndisable(\"ForEachIterable\")");
        assertEquals(List.of("compileJava: IfChainToSwitch is set to WARN, not ERROR",
                "compileTestJava: ForEachIterable is set to OFF, not ERROR"), gateProblems(script));
    }

    @Test
    void aCheckSetInAFormTheTestCannotReadFailsRatherThanPasses() {
        var script = fixture(ALL_AT_ERROR + "\nchecks.put(\"UnnecessaryAnonymousClass\", CheckSeverity.WARN)",
                TEST_COMPILE_ENABLED + "\n" + ALL_AT_ERROR);
        assertEquals(List.of("compileJava: UnnecessaryAnonymousClass is set in a form this test does not read"),
                gateProblems(script));
    }

    @Test
    void aTestCompileWithErrorProneOffIsNamed() {
        var script = fixture(ALL_AT_ERROR, ALL_AT_ERROR);
        assertEquals(List.of("compileTestJava: Error Prone is off: restore " + TEST_COMPILE_ENABLED),
                gateProblems(script));
    }

    @Test
    void aMissingTestCompileBlockIsNamed() {
        var script = fixture(ALL_AT_ERROR, TEST_COMPILE_ENABLED + "\n" + ALL_AT_ERROR)
                .replace(TEST_COMPILE_BLOCK, "tasks.named<JavaCompile>(\"compileOtherJava\")");
        assertEquals(List.of("compileTestJava: no " + ERROR_PRONE_BLOCK + " block in " + TEST_COMPILE_BLOCK),
                gateProblems(script));
    }

    private static String fixture(String mainBlock, String testBlock) {
        return """
                val idiomChecks = listOf(%s)
                tasks.withType<JavaCompile>().configureEach {
                    options.errorprone {
                %s
                    }
                }
                tasks.named<JavaCompile>("compileTestJava") {
                    options.errorprone {
                %s
                    }
                }
                """.formatted(BRANCHING_CHECKS.stream().map(c -> "\"" + c + "\"").collect(Collectors.joining(", ")),
                mainBlock, testBlock);
    }

    private static String explicitChecksExcept(String dropped) {
        return BRANCHING_CHECKS.stream().filter(c -> !c.equals(dropped))
                .map(c -> "check(\"" + c + "\", CheckSeverity.ERROR)").collect(Collectors.joining("\n"));
    }

    private static List<String> gateProblems(String script) {
        return gateProblems(script, BRANCHING_CHECKS);
    }

    /** Each compile whose Error Prone block turns every check off, Error Prone's error-level ones with them. */
    private static List<String> allChecksOff(String script) {
        var blocks = new LinkedHashMap<String, String>();
        blocks.put("compileJava", errorProneBlock(script, MAIN_COMPILE_BLOCK));
        blocks.put("compileTestJava", errorProneBlock(script, TEST_COMPILE_BLOCK));
        return blocks.entrySet().stream()
                .filter(b -> b.getValue() != null && b.getValue().contains(ALL_CHECKS_OFF))
                .map(b -> b.getKey() + ": " + ALL_CHECKS_OFF + " leaves out Error Prone's error-level checks").toList();
    }

    private static List<String> gateProblems(String script, List<String> gated) {
        var lists = CHECK_LIST.matcher(script).results()
                .collect(Collectors.toUnmodifiableMap(r -> r.group(1), r -> quotedNames(r.group(2)),
                        (first, second) -> second));
        var mainBlock = errorProneBlock(script, MAIN_COMPILE_BLOCK);
        var testBlock = errorProneBlock(script, TEST_COMPILE_BLOCK);
        var problems = new ArrayList<String>();
        if (mainBlock == null) {
            problems.add("compileJava: no " + ERROR_PRONE_BLOCK + " block in " + MAIN_COMPILE_BLOCK);
        } else {
            problems.addAll(blockProblems("compileJava", mainBlock, lists, gated));
        }
        if (testBlock == null) {
            problems.add("compileTestJava: no " + ERROR_PRONE_BLOCK + " block in " + TEST_COMPILE_BLOCK);
        } else if (!testBlock.contains(TEST_COMPILE_ENABLED)) {
            // The shared block enables Error Prone on compileJava alone, so without this the test compile runs none.
            problems.add("compileTestJava: Error Prone is off: restore " + TEST_COMPILE_ENABLED);
        } else {
            problems.addAll(blockProblems("compileTestJava", testBlock, lists, gated));
        }
        return problems;
    }

    private static List<String> blockProblems(String compile, String block, Map<String, List<String>> lists,
                                              List<String> gated) {
        var severities = new HashMap<String, String>();
        var call = SEVERITY_CALL.matcher(block);
        while (call.find()) {
            severities.putAll(severitiesSetBy(call, lists));
        }
        // A name left over is set some other way, so its severity cannot be read: fail rather than guess.
        var unread = SEVERITY_CALL.matcher(block).replaceAll("");
        return gated.stream().flatMap(check -> problem(compile, check, severities.get(check), unread).stream()).toList();
    }

    private static Map<String, String> severitiesSetBy(Matcher call, Map<String, List<String>> lists) {
        if (call.group("name") != null) {
            return Map.of(call.group("name"), call.group("severity"));
        }
        if (call.group("list") != null) {
            return allAt(lists.getOrDefault(call.group("list"), List.of()), call.group("listSeverity"));
        }
        var severity = switch (call.group("verb")) {
            case "enable" -> "DEFAULT";
            case "disable" -> "OFF";
            case "warn" -> "WARN";
            default -> "ERROR";
        };
        return allAt(quotedNames(call.group("names")), severity);
    }

    private static Map<String, String> allAt(List<String> checks, String severity) {
        return checks.stream().collect(Collectors.toUnmodifiableMap(c -> c, _ -> severity, (first, second) -> second));
    }

    private static Optional<String> problem(String compile, String check, String severity, String unread) {
        if (unread.contains("\"" + check + "\"")) {
            return Optional.of(compile + ": " + check + " is set in a form this test does not read");
        }
        if (severity == null) {
            return Optional.of(compile + ": " + check + " is not set");
        }
        return severity.equals("ERROR") ? Optional.empty()
                : Optional.of(compile + ": " + check + " is set to " + severity + ", not ERROR");
    }

    private static List<String> quotedNames(String text) {
        return QUOTED_NAME.matcher(text).results().map(r -> r.group(1)).toList();
    }

    /** The body of the options.errorprone block directly inside the given task block, or null when either is gone. */
    private static String errorProneBlock(String script, String taskBlock) {
        int task = script.indexOf(taskBlock);
        var taskBody = task < 0 ? null : braceBody(script, task + taskBlock.length());
        int options = taskBody == null ? -1 : taskBody.indexOf(ERROR_PRONE_BLOCK);
        return options < 0 ? null : braceBody(taskBody, options + ERROR_PRONE_BLOCK.length());
    }

    /** What lies between the brace that opens right after {@code from} and the brace that closes it, or null. */
    static String braceBody(String text, int from) {
        int open = text.length() - text.substring(from).stripLeading().length();
        if (open == text.length() || text.charAt(open) != '{') {
            return null;
        }
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            if (text.charAt(i) == '{') {
                depth++;
            } else if (text.charAt(i) == '}' && --depth == 0) {
                return text.substring(open + 1, i);
            }
        }
        return null;
    }
}
