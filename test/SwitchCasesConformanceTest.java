import com.sun.source.tree.CaseLabelTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConstantCaseLabelTree;
import com.sun.source.tree.DefaultCaseLabelTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.PatternCaseLabelTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.SwitchTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A switch over one of JClaw's own enums or sealed types lists every case and has no {@code default} (JF-1331, the rule
 * in {@code .claude/commands/quality.md}), so whoever adds a constant or a subtype is told of every switch to update.
 * With no {@code default} the compiler tells them, except at a statement over an enum, which compiles with a constant
 * missing: this reports that one too. A switch over a JDK or library type is passed over and keeps its {@code default},
 * since a bump that adds a constant would otherwise fail the compile, or have a statement ignore it. A type pattern on
 * the switched type itself, a {@code default} by another name, goes unseen. {@code archunit_store/switch-defaults} lists
 * the switches kept as they are for a reason. Only a file holding a switch its labels leave open is attributed, against
 * the compiled classes, since attributing the whole tree costs several times as much.
 */
class SwitchCasesConformanceTest extends UnitTest {

    private static final Path ROOT = Path.of(Play.applicationPath.getAbsolutePath());
    private static final Path STORE = ROOT.resolve("archunit_store").resolve("switch-defaults");
    private static final Pattern SWITCH = Pattern.compile("\\bswitch\\s*\\(");

    private record Source(String path, String text) {}

    private record Site(String file, long line, String type, String problem) {
        String key() {
            return file + " | " + type;
        }

        String where() {
            return file + ":" + line + " switch over " + type + " " + problem;
        }
    }

    private record Parsed(JavacTask task, List<CompilationUnitTree> units) {}

    private record Verdict(List<String> unlisted, List<String> stale) {}

    @Test
    void everySwitchOverAnEnumOrSealedTypeOfJClawsListsItsCases() throws IOException {
        var verdict = judge(scan(repoSources()), stored(Files.readAllLines(STORE)));
        for (var line : verdict.stale()) {
            System.out.println(STORE.getFileName() + " lists more switches than the source holds; delete the line, or"
                    + " lower its count, by hand: " + line);
        }
        assertEquals(List.of(), verdict.unlisted(), "list each case these switches leave out and drop default, giving a"
                + " case the default handled the default's body and one a statement ignores an empty body"
                + " (.claude/commands/quality.md, Phase 4), so adding a constant or subtype names every switch to update."
                + " A switch that must stay as it is gets a line in archunit_store/" + STORE.getFileName() + ", once the"
                + " operator agrees: file | switched type | count | reason");
    }

    @Test
    void aDefaultOrAnOmittedConstantIsReportedOnlyOverATypeOfJClaws() {
        var source = """
                import java.time.DayOfWeek;
                import java.util.function.Supplier;

                class Probe {
                    enum Color { RED, GREEN, BLUE }

                    sealed interface Shape {
                        record Circle(int r) implements Shape {}
                        sealed interface Polygon extends Shape {}
                        record Square(int side) implements Polygon {}
                        record Triangle(int base) implements Polygon {}
                    }

                    static final String RED = "RED";
                    Supplier<Color> field = () -> switch (Color.RED) { case RED -> Color.GREEN; default -> Color.RED; };

                    int reported(Color c, Shape s) {
                        int n = switch (c) {
                            case RED -> 1;
                            default -> 2;
                        };
                        switch (c) {
                            case RED:
                                n++;
                                break;
                            default:
                        }
                        n += switch (c) { case RED, GREEN, BLUE -> 1; case null, default -> 2; };
                        switch (c) { case RED, Color.BLUE -> n++; }
                        n += switch (s) {
                            case Shape.Square(var side) when side > 1 -> 1;
                            case Shape.Circle _ -> 3;
                            default -> 4;
                        };
                        switch (s) { case Shape.Circle _ -> n++; case Shape.Polygon _ -> n--; default -> { } }
                        return n;
                    }

                    <T extends Shape> int bounded(T s) {
                        return switch (s) { default -> 1; };
                    }

                    int passed(Color c, Shape s, String text, DayOfWeek day, Object any, int i) {
                        int n = switch (c) { case RED -> 1; case GREEN, BLUE -> 2; };
                        switch (c) { case RED -> n++; case GREEN, BLUE -> { } }
                        n += switch (s) { case Shape.Circle _ -> 1; case Shape.Polygon _ -> 2; };
                        n += switch (text) { case "a" -> 1; default -> 2; };
                        n += switch (text) { case RED -> 1; default -> 2; };
                        n += switch (day) { case MONDAY -> 1; default -> 2; };
                        switch (day) { case MONDAY -> n++; }
                        n += switch (any) { case Color _ -> 1; case Shape _ -> 2; default -> 3; };
                        return switch (i) { case -1 -> n; default -> i; };
                    }
                }
                """;

        assertEquals(List.of(
                "x.java:15 switch over Probe.Color ends in default instead of listing GREEN, BLUE",
                "x.java:18 switch over Probe.Color ends in default instead of listing GREEN, BLUE",
                "x.java:22 switch over Probe.Color ends in default instead of listing GREEN, BLUE",
                "x.java:28 switch over Probe.Color ends in default though it lists every case",
                "x.java:29 switch over Probe.Color leaves out GREEN, which the compiler allows in a statement",
                "x.java:30 switch over Probe.Shape ends in default instead of listing Square, Triangle",
                "x.java:35 switch over Probe.Shape ends in default though it lists every case",
                "x.java:40 switch over Probe.Shape ends in default instead of listing Circle, Square, Triangle"),
                scan(List.of(new Source("x.java", source))).stream().map(Site::where).toList());
    }

    @Test
    void aSwitchAboveItsListedCountFailsAndALineWithNoSwitchLeftPasses() {
        var found = List.of(new Site("a.java", 3, "A", "x"), new Site("a.java", 5, "A", "x"),
                new Site("b.java", 7, "B", "y"), new Site("c.java", 9, "A", "z"));

        var verdict = judge(found, stored(List.of("# a comment", "", "a.java | A | 1 | why", "b.java | B | 2 | why",
                "d.java | D | 1 | why")));

        assertEquals(List.of("a.java:3 switch over A x", "a.java:5 switch over A x", "c.java:9 switch over A z"),
                verdict.unlisted());
        assertEquals(List.of("b.java | B | 2 (1 in the source)", "d.java | D | 1 (0 in the source)"), verdict.stale());
    }

    private static Verdict judge(List<Site> found, Map<String, Integer> stored) {
        var counts = found.stream().collect(Collectors.toUnmodifiableMap(Site::key, _ -> 1, Integer::sum));
        return new Verdict(
                found.stream().filter(site -> counts.get(site.key()) > stored.getOrDefault(site.key(), 0)).map(Site::where)
                        .toList(),
                stored.entrySet().stream().filter(line -> counts.getOrDefault(line.getKey(), 0) < line.getValue())
                        .map(line -> line.getKey() + " | " + line.getValue() + " (" + counts.getOrDefault(line.getKey(), 0)
                                + " in the source)").toList());
    }

    private static Map<String, Integer> stored(List<String> lines) {
        var stored = new TreeMap<String, Integer>();
        for (var line : lines) {
            if (line.isBlank() || line.startsWith("#")) continue;
            var fields = line.split(" \\| ", 4);
            assertTrue(fields.length == 4 && !fields[3].isBlank(),
                    "a store line needs file | switched type | count | reason: " + line);
            assertNull(stored.put(fields[0] + " | " + fields[1], Integer.parseInt(fields[2])),
                    "a store line is listed twice: " + line);
        }
        return stored;
    }

    private static List<Source> repoSources() throws IOException {
        var sources = new ArrayList<Source>();
        for (var tree : List.of("app", "test")) {
            try (var files = Files.walk(ROOT.resolve(tree))) {
                for (var file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                    var text = Files.readString(file);
                    if (SWITCH.matcher(text).find()) sources.add(new Source(ROOT.relativize(file).toString(), text));
                }
            }
        }
        return sources;
    }

    private static List<Site> scan(List<Source> sources) {
        var open = parse(sources).units().stream().filter(unit -> !openSwitches(unit).isEmpty())
                .map(SwitchCasesConformanceTest::path).collect(Collectors.toUnmodifiableSet());
        var parsed = parse(sources.stream().filter(source -> open.contains(source.path())).toList());
        try {
            parsed.task().analyze();
        } catch (IOException e) {
            throw new AssertionError("javac could not read the sources", e);
        }
        return parsed.units().stream().flatMap(unit -> openSwitches(unit).stream()
                .flatMap(path -> site(path, unit, parsed.task()).stream())).toList();
    }

    private static Parsed parse(List<Source> sources) {
        var units = sources.stream().map(source -> new SimpleJavaFileObject(ROOT.resolve(source.path()).toUri(),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source.text();
            }
        }).toList();
        var classes = ROOT.resolve("build").resolve("classes").resolve("java");
        var classpath = String.join(File.pathSeparator, classes.resolve("main").toString(),
                classes.resolve("test").toString(), System.getProperty("java.class.path"));
        var task = (JavacTask) ToolProvider.getSystemJavaCompiler().getTask(null, null, new DiagnosticCollector<>(),
                List.of("-proc:none", "-classpath", classpath), null, units);
        var parsed = new ArrayList<CompilationUnitTree>();
        try {
            task.parse().forEach(parsed::add);
        } catch (IOException e) {
            throw new AssertionError("javac could not read the sources", e);
        }
        return new Parsed(task, parsed);
    }

    private static String path(CompilationUnitTree unit) {
        return ROOT.relativize(Path.of(unit.getSourceFile().toUri())).toString();
    }

    /**
     * The switches whose labels do not already rule a report out: a literal names no enum's or sealed type's case, and
     * the compiler refuses an expression, or a statement with a pattern, that has no default and leaves a case out.
     */
    private static List<TreePath> openSwitches(CompilationUnitTree unit) {
        var open = new ArrayList<TreePath>();
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitSwitch(SwitchTree tree, Void unused) {
                addIfOpen(tree.getCases(), true);
                return super.visitSwitch(tree, unused);
            }

            @Override
            public Void visitSwitchExpression(SwitchExpressionTree tree, Void unused) {
                addIfOpen(tree.getCases(), false);
                return super.visitSwitchExpression(tree, unused);
            }

            private void addIfOpen(List<? extends CaseTree> cases, boolean statement) {
                var labels = labels(cases);
                if (labels.stream().anyMatch(SwitchCasesConformanceTest::isLiteral)) return;
                if (hasDefault(labels) || statement && labels.stream().noneMatch(PatternCaseLabelTree.class::isInstance)) {
                    open.add(getCurrentPath());
                }
            }
        }.scan(unit, null);
        return open;
    }

    private static List<CaseLabelTree> labels(List<? extends CaseTree> cases) {
        return cases.stream().<CaseLabelTree>flatMap(c -> c.getLabels().stream()).toList();
    }

    private static boolean hasDefault(List<CaseLabelTree> labels) {
        return labels.stream().anyMatch(DefaultCaseLabelTree.class::isInstance);
    }

    private static boolean isLiteral(CaseLabelTree label) {
        return label instanceof ConstantCaseLabelTree constant
                && constant.getConstantExpression() instanceof LiteralTree literal && literal.getValue() != null;
    }

    private static Optional<Site> site(TreePath path, CompilationUnitTree unit, JavacTask task) {
        var trees = Trees.instance(task);
        var types = task.getTypes();
        var tree = path.getLeaf();
        var selector = tree instanceof SwitchTree s ? s.getExpression() : ((SwitchExpressionTree) tree).getExpression();
        var cases = tree instanceof SwitchTree s ? s.getCases() : ((SwitchExpressionTree) tree).getCases();
        var file = path(unit);
        long line = unit.getLineMap().getLineNumber(trees.getSourcePositions().getStartPosition(unit, tree));
        var switched = trees.getTypeMirror(new TreePath(path, selector));
        assertTrue(switched != null && switched.getKind() != TypeKind.ERROR,
                "javac could not type the switch at " + file + ":" + line + ", so this test cannot judge it");
        if (!(types.asElement(types.erasure(switched)) instanceof TypeElement type) || !isJClaws(type, task)
                || type.getKind() != ElementKind.ENUM && !type.getModifiers().contains(Modifier.SEALED)) {
            return Optional.empty();
        }
        var constants = labels(cases).stream().filter(ConstantCaseLabelTree.class::isInstance)
                .map(label -> simpleName(((ConstantCaseLabelTree) label).getConstantExpression()))
                .collect(Collectors.toUnmodifiableSet());
        var patterns = cases.stream().filter(c -> c.getGuard() == null).flatMap(c -> c.getLabels().stream())
                .filter(PatternCaseLabelTree.class::isInstance).map(label -> ((PatternCaseLabelTree) label).getPattern())
                .map(pattern -> types.erasure(trees.getTypeMirror(new TreePath(path, pattern)))).toList();
        var leftOut = String.join(", ", leftOut(type, constants, patterns, types));
        if (!hasDefault(labels(cases))) {
            return leftOut.isEmpty() ? Optional.empty() : Optional.of(new Site(file, line, type.toString(),
                    "leaves out " + leftOut + ", which the compiler allows in a statement"));
        }
        return Optional.of(new Site(file, line, type.toString(), leftOut.isEmpty()
                ? "ends in default though it lists every case" : "ends in default instead of listing " + leftOut));
    }

    /** The constants or permitted subtypes of {@code type} that neither {@code constants} nor {@code patterns} cover. */
    private static List<String> leftOut(TypeElement type, Set<String> constants, List<TypeMirror> patterns, Types types) {
        if (patterns.stream().anyMatch(pattern -> types.isSubtype(types.erasure(type.asType()), pattern))) return List.of();
        if (type.getKind() == ElementKind.ENUM) {
            return type.getEnclosedElements().stream().filter(member -> member.getKind() == ElementKind.ENUM_CONSTANT)
                    .map(constant -> constant.getSimpleName().toString()).filter(name -> !constants.contains(name)).toList();
        }
        if (!type.getModifiers().contains(Modifier.SEALED)) return List.of(type.getSimpleName().toString());
        return type.getPermittedSubclasses().stream()
                .flatMap(subtype -> leftOut((TypeElement) types.asElement(subtype), constants, patterns, types).stream())
                .distinct().toList();
    }

    private static String simpleName(Tree constant) {
        var name = constant.toString();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    /** Whether {@code type} is compiled from this checkout: a library's class comes from a jar, the JDK's from its image. */
    private static boolean isJClaws(TypeElement type, JavacTask task) {
        return task.getElements().getFileObjectOf(type).toUri().toString().startsWith(ROOT.toUri().toString());
    }
}
