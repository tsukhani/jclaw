import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import javax.tools.ToolProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The build-time lint gate's own guard rail (JF-1578).
 *
 * <p>javac's this-escape and dangling-doc-comments lints, which judge only JClaw's own code, fail {@code compileJava}
 * and {@code compileTestJava} through {@code -Xlint} and {@code -Werror}, with {@code -Xlint:none} turning every
 * other lint off, the removal lint javac runs by default among them: a library or JDK bump that deprecates an API
 * JClaw calls leaves a note and never fails the build ({@link DeprecatedApiConformanceTest} judges the JDK's and
 * JClaw's deprecations). Nothing else in the suite would notice a flag dropped from either compile, so these
 * assertions read {@code build.gradle.kts}, then run the arguments it gives each compile through this JDK's javac on
 * one probe per lint and on calls to deprecated APIs.
 */
class CompilerLintGateConformanceTest extends UnitTest {

    private static final List<String> COMPILES = List.of("compileJava", "compileTestJava");
    private static final List<String> LINTS = List.of("this-escape", "dangling-doc-comments");
    private static final String GATE_ARGS = "\"-Xlint:none\", \"-Xlint:" + String.join(",", LINTS) + "\", \"-Werror\"";

    /** The blocks this test reads compilerArgs from: every JavaCompile, one by name, or a list of names. */
    private static final Pattern COMPILE_BLOCK = Pattern.compile(
            "tasks\\.withType<JavaCompile>\\(\\)\\.configureEach\\s*(?=\\{)"
                    + "|tasks\\.named<JavaCompile>\\(\"(?<named>\\w+)\"\\)\\s*(?=\\{)"
                    + "|listOf\\((?<names>[^)]*)\\)\\.forEach\\s*\\{\\s*(?<each>\\w+)\\s*->\\s*"
                    + "tasks\\.named<JavaCompile>\\(\\k<each>\\)\\s*(?=\\{)");

    private static final String QUOTED = "\"[^\"]*\"";
    private static final String QUOTED_LIST = QUOTED + "(?:\\s*,\\s*" + QUOTED + ")*";
    private static final Pattern ARGS_ADDED = Pattern.compile("compilerArgs\\s*(?:"
            + "\\.add\\(\\s*(?<add>" + QUOTED + ")\\s*\\)"
            + "|\\.addAll\\(\\s*listOf\\((?<addAll>" + QUOTED_LIST + ")\\)\\s*\\)"
            + "|\\+=\\s*(?<plus>" + QUOTED + ")"
            + "|\\+=\\s*listOf\\((?<plusAll>" + QUOTED_LIST + ")\\))");
    private static final List<String> ARGS_GROUPS = List.of("add", "addAll", "plus", "plusAll");
    private static final Pattern COMPILER_ARGS = Pattern.compile("\\bcompilerArgs\\b");
    private static final Pattern QUOTED_TEXT = Pattern.compile("\"([^\"]*)\"");

    /** Measured on JDK 25. */
    private static final String NOWARN_EFFECT = "silences this-escape and dangling-doc-comments";

    /** Gradle settings that defeat the gate without a compilerArgs entry this test would see. */
    private static final List<SwitchOff> SWITCH_OFFS = List.of(
            new SwitchOff("isWarnings", "passes -nowarn, which " + NOWARN_EFFECT),
            new SwitchOff("isFailOnError", "lets a failed compile pass"));

    private static final Pattern WARNED = Pattern.compile("warning: \\[([\\w-]+)]");
    private static final String WERROR_ERROR = "error: warnings found and -Werror specified";
    /** The note javac prints in place of a warning for a deprecation whose lint is off. */
    private static final Pattern NOTED = Pattern.compile("Note: \\S+ uses or overrides a deprecated API( that is marked "
            + "for removal)?\\.");

    /** A library of the probes' own, so no library bump can break them. */
    private static final String LIBRARY = """
            package probelib;
            public class Library {
                @Deprecated public static void old() { }
                @Deprecated(forRemoval = true) public static void doomed() { }
            }
            """;

    private static final List<Probe> PROBES = List.of(
            new Probe("this-escape", "public class Probe { public Probe() { init(); } protected void init() { } }"),
            new Probe("dangling-doc-comments",
                    "public class Probe { @SuppressWarnings(\"unused\") /** Documents nothing. */ void probe() { } }"),
            new Probe("deprecated-jdk",
                    "public class Probe { Object url() throws Exception { return new java.net.URL(\"https://example.com\"); } }"),
            new Probe("deprecated-library",
                    "public class Probe { void call() { probelib.Library.old(); probelib.Library.doomed(); } }"),
            new Probe("clean", "public class Probe { }"));

    private record SwitchOff(String token, String effect) {}

    private record Probe(String name, String source) {}

    /** A JavaCompile block's body, from its opening to its closing brace, and the compiles it configures. */
    private record Block(int open, int close, List<String> compiles) {}

    /** What javac made of one probe, and everything it printed. */
    private record ProbeRun(String outcome, String output) {}

    private static String buildScript() throws IOException {
        return ResourceLeakGateConformanceTest.withoutComments(
                Files.readString(Path.of(Play.applicationPath.getAbsolutePath(), "build.gradle.kts")));
    }

    @Test
    void theBuildPassesXlintNoneTheTwoLintsAndWerrorToBothCompiles() throws Exception {
        assertEquals(List.of(), gateProblems(buildScript()),
                "JF-1578's lints must fail both compiles, and no other lint may: give compileJava and compileTestJava "
                        + "options.compilerArgs.addAll(listOf(" + GATE_ARGS + ")) in build.gradle.kts");
    }

    @Test
    void theArgumentsEachCompileGetsFailEachLintProbeAndCompileADeprecatedJdkOrLibraryCall(@TempDir Path dir)
            throws Exception {
        var expected = List.of(
                "this-escape: warned [this-escape], noted [], failed by -Werror",
                "dangling-doc-comments: warned [dangling-doc-comments], noted [], failed by -Werror",
                "deprecated-jdk: warned [], noted [deprecation], compiled",
                "deprecated-library: warned [], noted [deprecation, removal], compiled",
                "clean: warned [], noted [], compiled");
        var library = compileLibrary(dir.resolve("library"));
        var args = compilerArgs(buildScript(), new ArrayList<>());
        for (var compile : COMPILES) {
            var runs = PROBES.stream()
                    .map(probe -> compileProbe(args.get(compile), library, probe, dir.resolve(compile))).toList();
            assertEquals(expected, runs.stream().map(ProbeRun::outcome).toList(), compile + " compiled each probe with "
                    + args.get(compile) + " and javac printed:\n"
                    + String.join("\n", runs.stream().map(ProbeRun::output).toList()));
        }
    }

    @Test
    void aCompileLeftOutOfTheListIsNamed() {
        var script = """
                listOf("compileJava").forEach { taskName ->
                    tasks.named<JavaCompile>(taskName) {
                        options.compilerArgs.addAll(listOf(%s))
                    }
                }
                """.formatted(GATE_ARGS);
        assertEquals(List.of("compileTestJava: -Xlint does not enable this-escape, dangling-doc-comments",
                        "compileTestJava: no -Xlint:none, so a lint javac runs by default, removal among them, fails the "
                                + "compile on a library's or the JDK's deprecation",
                        "compileTestJava: no -Werror, so the lints only warn"),
                gateProblems(script));
    }

    @Test
    void aLintLeftOutOfOneCompileIsNamed() {
        var script = """
                tasks.named<JavaCompile>("compileJava") {
                    options.compilerArgs.addAll(listOf(%s))
                }
                tasks.named<JavaCompile>("compileTestJava") {
                    options.compilerArgs.addAll(listOf("-Xlint:none", "-Xlint:dangling-doc-comments", "-Werror"))
                }
                """.formatted(GATE_ARGS);
        assertEquals(List.of("compileTestJava: -Xlint does not enable this-escape"), gateProblems(script));
    }

    @Test
    void xlintNoneLeftOutOfOneCompileIsNamed() {
        var script = """
                tasks.named<JavaCompile>("compileJava") {
                    options.compilerArgs.addAll(listOf("-Xlint:this-escape,dangling-doc-comments", "-Werror"))
                }
                tasks.named<JavaCompile>("compileTestJava") {
                    options.compilerArgs.addAll(listOf(%s))
                }
                """.formatted(GATE_ARGS);
        assertEquals(List.of("compileJava: no -Xlint:none, so a lint javac runs by default, removal among them, fails "
                + "the compile on a library's or the JDK's deprecation"), gateProblems(script));
    }

    @Test
    void theSharedBlockReachesBothCompilesInEveryAddForm() {
        var script = """
                tasks.withType<JavaCompile>().configureEach {
                    options.compilerArgs.add("-Xlint:none")
                    options.compilerArgs += listOf("-Xlint:this-escape", "-Xlint:dangling-doc-comments")
                    options.compilerArgs += "-Werror"
                }
                """;
        assertEquals(List.of(), gateProblems(script));
    }

    @Test
    void compilerArgsChangedInAFormThisTestCannotReadFailsRatherThanPasses() {
        var script = """
                tasks.withType<JavaCompile>().configureEach {
                    options.compilerArgs.addAll(listOf(%s))
                }
                tasks.named<JavaCompile>("compileJava") {
                    options.compilerArgs = mutableListOf("-Xlint:all")
                }
                tasks.compileTestJava { options.compilerArgs.add("-Xlint:none") }
                """.formatted(GATE_ARGS);
        assertEquals(List.of(
                "build.gradle.kts: compilerArgs changed in a form this test does not read: "
                        + "compilerArgs = mutableListOf(\"-Xlint:all\")",
                "build.gradle.kts: compilerArgs changed outside a JavaCompile block this test reads: "
                        + "compilerArgs.add(\"-Xlint:none\") }"), gateProblems(script));
    }

    @Test
    void settingsThatSilenceTheLintsOrPassAFailedCompileAreNamed() {
        var script = """
                tasks.withType<JavaCompile>().configureEach {
                    options.compilerArgs.addAll(listOf(%s))
                    options.isWarnings = false
                    options.isFailOnError = false
                }
                tasks.named<JavaCompile>("compileTestJava") {
                    options.compilerArgs.add("-nowarn")
                }
                """.formatted(GATE_ARGS);
        assertEquals(List.of(
                "compileTestJava: -nowarn " + NOWARN_EFFECT,
                "build.gradle.kts: isWarnings passes -nowarn, which " + NOWARN_EFFECT,
                "build.gradle.kts: isFailOnError lets a failed compile pass"), gateProblems(script));
    }

    private static List<String> gateProblems(String script) {
        var unreadable = new ArrayList<String>();
        var args = compilerArgs(script, unreadable);
        return Stream.of(COMPILES.stream().flatMap(compile -> compileProblems(compile, args.get(compile)).stream()),
                unreadable.stream(),
                SWITCH_OFFS.stream().filter(off -> script.contains(off.token()))
                        .map(off -> "build.gradle.kts: " + off.token() + " " + off.effect()))
                .flatMap(problems -> problems).toList();
    }

    private static List<String> compileProblems(String compile, List<String> args) {
        var enabled = args.stream().filter(arg -> arg.equals("-Xlint") || arg.startsWith("-Xlint:"))
                .flatMap(arg -> arg.equals("-Xlint") ? Stream.of("all")
                        : Arrays.stream(arg.substring("-Xlint:".length()).split(",")))
                .toList();
        var missing = LINTS.stream().filter(lint -> !enabled.contains(lint) && !enabled.contains("all")).toList();
        var problems = new ArrayList<String>();
        if (!missing.isEmpty()) {
            problems.add(compile + ": -Xlint does not enable " + String.join(", ", missing));
        }
        if (!enabled.contains("none")) {
            problems.add(compile + ": no -Xlint:none, so a lint javac runs by default, removal among them, fails the "
                    + "compile on a library's or the JDK's deprecation");
        }
        if (!args.contains("-Werror")) {
            problems.add(compile + ": no -Werror, so the lints only warn");
        }
        if (args.contains("-nowarn")) {
            problems.add(compile + ": -nowarn " + NOWARN_EFFECT);
        }
        return problems;
    }

    /** Every argument each compile is given, in script order; a use of compilerArgs it cannot read goes to problems. */
    private static Map<String, List<String>> compilerArgs(String script, List<String> problems) {
        var blocks = COMPILE_BLOCK.matcher(script).results().map(block -> {
            var body = BranchingIdiomGateConformanceTest.braceBody(script, block.end());
            int close = body == null ? script.length() : block.end() + 1 + body.length();
            return new Block(block.end(), close, compilesConfiguredBy(block));
        }).toList();
        var args = new LinkedHashMap<String, List<String>>();
        COMPILES.forEach(compile -> args.put(compile, new ArrayList<>()));
        var uses = COMPILER_ARGS.matcher(script);
        while (uses.find()) {
            int at = uses.start();
            int lineEnd = script.indexOf('\n', at);
            var line = script.substring(at, lineEnd < 0 ? script.length() : lineEnd).strip();
            var added = ARGS_ADDED.matcher(script).region(at, script.length());
            var owner = blocks.stream().filter(block -> block.open() < at && at < block.close())
                    .reduce((_, inner) -> inner);
            if (!added.lookingAt()) {
                problems.add("build.gradle.kts: compilerArgs changed in a form this test does not read: " + line);
            } else if (owner.isEmpty()) {
                problems.add("build.gradle.kts: compilerArgs changed outside a JavaCompile block this test reads: "
                        + line);
            } else {
                var values = quoted(ARGS_GROUPS.stream().map(added::group).filter(Objects::nonNull).findFirst()
                        .orElseThrow());
                owner.orElseThrow().compiles().stream().filter(args::containsKey)
                        .forEach(compile -> args.get(compile).addAll(values));
            }
        }
        return args;
    }

    private static List<String> compilesConfiguredBy(MatchResult block) {
        if (block.group("named") != null) {
            return List.of(block.group("named"));
        }
        return block.group("names") != null ? quoted(block.group("names")) : COMPILES;
    }

    /** Compiles {@link #LIBRARY} with javac's defaults, for the probes' class path. */
    private static Path compileLibrary(Path dir) throws IOException {
        var source = Files.writeString(Files.createDirectories(dir.resolve("probelib")).resolve("Library.java"), LIBRARY);
        var printed = new ByteArrayOutputStream();
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, printed, printed, "-d", dir.toString(),
                source.toString()), "the probe library compiles:\n" + printed.toString(StandardCharsets.UTF_8));
        return dir;
    }

    private static ProbeRun compileProbe(List<String> args, Path library, Probe probe, Path dir) {
        try {
            var probeDir = Files.createDirectories(dir.resolve(probe.name()));
            var source = Files.writeString(probeDir.resolve("Probe.java"), probe.source());
            var command = Stream.concat(args.stream(),
                    Stream.of("-cp", library.toString(), "-d", probeDir.toString(), source.toString()))
                    .toArray(String[]::new);
            var printed = new ByteArrayOutputStream();
            int exit = ToolProvider.getSystemJavaCompiler().run(null, printed, printed, command);
            var output = printed.toString(StandardCharsets.UTF_8);
            var warned = WARNED.matcher(output).results().map(result -> result.group(1)).toList();
            var noted = NOTED.matcher(output).results()
                    .map(result -> result.group(1) == null ? "deprecation" : "removal").toList();
            var failure = output.contains(WERROR_ERROR) ? "failed by -Werror" : "failed";
            return new ProbeRun(probe.name() + ": warned " + warned + ", noted " + noted + ", "
                    + (exit == 0 ? "compiled" : failure), probe.name() + ":\n" + output);
        } catch (IOException e) {
            throw new AssertionError("could not write the " + probe.name() + " probe under " + dir, e);
        }
    }

    private static List<String> quoted(String text) {
        return QUOTED_TEXT.matcher(text).results().map(result -> result.group(1)).toList();
    }
}
