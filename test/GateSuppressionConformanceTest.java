import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import javax.lang.model.element.Modifier;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The cheap way past a gate that fails the compile or the release is to suppress it (JF-1577). So every
 * {@code @SuppressWarnings} name in {@code app/} and {@code test/} that can silence one, and every comment that turns
 * Sonar off for its line, is listed in {@code archunit_store/gate-suppressions}: a new one fails until the code is
 * fixed or its line is added, with the operator's yes for an Error Prone check or a gated javac lint, or as a verdict
 * {@code /sonar}'s rules allow for a Sonar rule, which {@code /deploy} applies without asking. Every name counts but
 * javac's lints the build does not fail on, so an Error Prone check, built in or added later, needs no edit here;
 * {@code unused} counts as well, since Error Prone's UnusedVariable, which fails the compile, reads it (JF-1431). Lines
 * name the member, not a line number, so an edit above a site leaves the store alone. A line listing more sites than
 * the source holds passes and is printed, to be pruned by hand: until it is, a suppression of that name can come back
 * in that member unwatched. The vendored {@code app/com/aspose/} is not JClaw code.
 */
class GateSuppressionConformanceTest extends UnitTest {

    private static final Path ROOT = Path.of(Play.applicationPath.getAbsolutePath());
    private static final Path STORE = ROOT.resolve("archunit_store").resolve("gate-suppressions");
    private static final Set<String> GATED_LINTS = Set.of("this-escape", "dangling-doc-comments");
    private static final Pattern LINT_KEY = Pattern.compile("(?m)^ {4}(\\S+)");
    private static final Set<String> UNWATCHED = unwatchedNames();
    private static final String SONAR_MARKER_NAME = "NOSONAR";
    private static final Pattern SONAR_MARKER = Pattern.compile("(?i)nosonar");

    private record Site(String file, long line, String name, String member) {
        String key() {
            return file + " | " + name + " | " + member;
        }

        String where() {
            return file + ":" + line + " " + name + " in " + member;
        }
    }

    private record Source(String path, String text) {}

    private record Span(int start, int end) {}

    @Test
    void everySuppressionThatCanSilenceAGateIsListed() throws IOException {
        var stored = stored();
        staleLines(Repo.SITES, stored).forEach(line -> System.out.println(STORE.getFileName() + " lists more"
                + " suppressions than the source holds; delete the line, or lower its count, by hand: " + line));
        assertEquals(List.of(), unlisted(Repo.SITES, stored), "these suppress a check a gate runs, and "
                + STORE.getFileName() + " does not list them. Fix the code the check reports instead. If it must stay"
                + " suppressed, add its line in the same commit: for an Error Prone check or a gated javac lint only"
                + " once the operator agrees, for a Sonar rule only as a verdict /sonar's rules allow. A name in <> is"
                + " one this test cannot read: write it as a string literal");
    }

    @Test
    void aSiteAboveItsListedCountFailsWhileALineAboveTheSourceOnlyIsPrinted() {
        var found = new TreeMap<>(Map.of(
                "a.java | S1 | A.m", List.of(new Site("a.java", 3, "S1", "A.m"), new Site("a.java", 5, "S1", "A.m")),
                "b.java | S2 | B.m", List.of(new Site("b.java", 7, "S2", "B.m")),
                "d.java | S4 | D.m", List.of(new Site("d.java", 9, "S4", "D.m")),
                "e.java | S5 | E.m", List.of(new Site("e.java", 2, "S5", "E.m"))));
        var stored = new TreeMap<>(Map.of("a.java | S1 | A.m", 1, "b.java | S2 | B.m", 2, "c.java | S3 | C.m", 1,
                "e.java | S5 | E.m", 1));
        assertEquals(List.of("a.java:3 S1 in A.m (2 in this member, 1 listed)",
                "a.java:5 S1 in A.m (2 in this member, 1 listed)", "d.java:9 S4 in D.m (1 in this member, 0 listed)"),
                unlisted(found, stored));
        assertEquals(List.of("b.java | S2 | B.m | 2 (1 in the source)", "c.java | S3 | C.m | 1 (0 in the source)"),
                staleLines(found, stored));
    }

    @Test
    void theScanReadsEveryFormOfTheAnnotationAndOnlyCommentsAsSonarMarkers() {
        var source = """
                @SuppressWarnings("unchecked")
                class Probe {
                    private static final String LEAK = "Must" + "BeClosed";

                    @SuppressWarnings("java:S1186")
                    Probe() { }

                    @SuppressWarnings({"rawtypes", "unused", "java:S107"})
                    void plain() { }

                    @SuppressWarnings(value = {LEAK, "all"})
                    void named(@SuppressWarnings("NullAway") String arg) {
                        @SuppressWarnings(Probe.LEAK) var a = 1;
                        @SuppressWarnings(Elsewhere.NAME) var b = 2;
                    }

                    @java.lang.SuppressWarnings({"deprecation", "this-escape"})
                    int field = 0; // NOSONAR

                    Runnable task = new Runnable() {
                        @SuppressWarnings("PatternMatchingInstanceof")
                        public void run() {
                            String s = "// NOSONAR";
                            String t = \"""
                                    /* NOSONAR */
                                    \""";
                        }
                    };
                    /* nosonar */
                }
                """;
        assertEquals(List.of("x.java:5 java:S1186 in Probe.<init>", "x.java:8 java:S107 in Probe.plain",
                "x.java:8 unused in Probe.plain", "x.java:11 MustBeClosed in Probe.named", "x.java:11 all in Probe.named",
                "x.java:12 NullAway in Probe.named", "x.java:13 MustBeClosed in Probe.named",
                "x.java:14 <unreadable: Elsewhere.NAME> in Probe.named", "x.java:17 this-escape in Probe.field",
                "x.java:18 NOSONAR in Probe.field", "x.java:21 PatternMatchingInstanceof in Probe.task.run",
                "x.java:29 NOSONAR in Probe"),
                scan(List.of(new Source("x.java", source))).stream()
                        .sorted(Comparator.comparingLong(Site::line).thenComparing(Site::name)).map(Site::where).toList());
    }

    /** Each site of a member holding more suppressions of a name than its store line lists, none listed when absent. */
    private static List<String> unlisted(Map<String, List<Site>> found, Map<String, Integer> stored) {
        return found.entrySet().stream()
                .filter(e -> e.getValue().size() > stored.getOrDefault(e.getKey(), 0))
                .flatMap(e -> e.getValue().stream().map(site -> site.where() + " (" + e.getValue().size()
                        + " in this member, " + stored.getOrDefault(e.getKey(), 0) + " listed)"))
                .toList();
    }

    /** Each store line listing more suppressions than the source holds. */
    private static List<String> staleLines(Map<String, List<Site>> found, Map<String, Integer> stored) {
        return stored.entrySet().stream()
                .filter(e -> found.getOrDefault(e.getKey(), List.of()).size() < e.getValue())
                .map(e -> e.getKey() + " | " + e.getValue() + " (" + found.getOrDefault(e.getKey(), List.of()).size()
                        + " in the source)")
                .toList();
    }

    /** javac's lints the build does not fail on, which no gate turns on. */
    private static Set<String> unwatchedNames() {
        var help = new ByteArrayOutputStream();
        ToolProvider.getSystemJavaCompiler().run(null, help, help, "--help-lint");
        var names = LINT_KEY.matcher(help.toString(StandardCharsets.UTF_8)).results().map(r -> r.group(1))
                .collect(Collectors.toCollection(HashSet::new));
        names.removeAll(GATED_LINTS);
        // Error Prone and Sonar read "all" as every check and rule of theirs.
        names.remove("all");
        return Set.copyOf(names);
    }

    /** The watched sites under {@code app/} and {@code test/} by store key, read once for both store checks. */
    private static final class Repo {
        static final Map<String, List<Site>> SITES = scanRepo();
    }

    private static Map<String, List<Site>> scanRepo() {
        var sources = new ArrayList<Source>();
        try {
            for (var tree : List.of("app", "test")) {
                try (var files = Files.walk(ROOT.resolve(tree))) {
                    for (var file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                        var path = ROOT.relativize(file).toString();
                        if (path.startsWith("app/com/aspose/")) continue;
                        var text = Files.readString(file);
                        if (text.contains("SuppressWarnings") || SONAR_MARKER.matcher(text).find()) {
                            sources.add(new Source(path, text));
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return scan(sources).stream().collect(Collectors.groupingBy(Site::key, TreeMap::new, Collectors.toUnmodifiableList()));
    }

    private static List<Site> scan(List<Source> sources) {
        var byUri = new HashMap<URI, Source>();
        var units = sources.stream().map(source -> {
            var uri = ROOT.resolve(source.path()).toUri();
            byUri.put(uri, source);
            return new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return source.text();
                }
            };
        }).toList();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var task = (JavacTask) ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, diagnostics, List.of("-proc:none"), null, units);
        var positions = Trees.instance(task).getSourcePositions();
        var sites = new ArrayList<Site>();
        try {
            for (var unit : task.parse()) {
                var source = byUri.get(unit.getSourceFile().toUri());
                sites.addAll(annotationSites(source.path(), unit, positions));
                sites.addAll(sonarMarkerSites(source, unit, positions));
            }
        } catch (IOException e) {
            throw new AssertionError("javac could not read the sources", e);
        }
        var errors = diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).toList();
        assertEquals(List.of(), errors, "a source that does not parse may hide a suppression");
        return sites;
    }

    private static List<Site> annotationSites(String file, CompilationUnitTree unit, SourcePositions positions) {
        var constants = constants(unit);
        var sites = new ArrayList<Site>();
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitAnnotation(AnnotationTree annotation, Void unused) {
                var type = annotation.getAnnotationType().toString();
                if (type.equals("SuppressWarnings") || type.equals("java.lang.SuppressWarnings")) {
                    var line = unit.getLineMap().getLineNumber(positions.getStartPosition(unit, annotation));
                    var member = member(getCurrentPath());
                    annotation.getArguments().stream()
                            .map(arg -> arg instanceof AssignmentTree assignment ? assignment.getExpression() : arg)
                            .flatMap(value -> value instanceof NewArrayTree array
                                    ? array.getInitializers().stream() : Stream.of(value))
                            .map(value -> constant(value, constants).orElseGet(() -> "<unreadable: " + value + ">"))
                            .filter(name -> !UNWATCHED.contains(name))
                            .forEach(name -> sites.add(new Site(file, line, name, member)));
                }
                return super.visitAnnotation(annotation, unused);
            }
        }.scan(unit, null);
        return sites;
    }

    /** The string an annotation value spells, through constants the same file declares. */
    private static Optional<String> constant(ExpressionTree value, Map<String, Set<String>> constants) {
        return switch (value) {
            case LiteralTree literal when literal.getValue() instanceof String text -> Optional.of(text);
            case ParenthesizedTree parenthesized -> constant(parenthesized.getExpression(), constants);
            case BinaryTree sum when sum.getKind() == Tree.Kind.PLUS -> constant(sum.getLeftOperand(), constants)
                    .flatMap(left -> constant(sum.getRightOperand(), constants).map(right -> left + right));
            case IdentifierTree _, MemberSelectTree _ -> Optional.ofNullable(constants.get(value.toString()))
                    .filter(texts -> texts.size() == 1).map(texts -> texts.iterator().next());
            default -> Optional.empty();
        };
    }

    /**
     * The values of the final string variables the file declares, by name and, for a field, by each class-qualified
     * form of it. A name with two values is left unread, since only javac's scoping could tell which one is meant.
     */
    private static Map<String, Set<String>> constants(CompilationUnitTree unit) {
        var constants = new HashMap<String, Set<String>>();
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitVariable(VariableTree variable, Void unused) {
                if (variable.getInitializer() != null && variable.getModifiers().getFlags().contains(Modifier.FINAL)) {
                    constant(variable.getInitializer(), Map.of()).ifPresent(text -> qualifiedNames(variable, getCurrentPath())
                            .forEach(name -> constants.computeIfAbsent(name, _ -> new HashSet<>()).add(text)));
                }
                return super.visitVariable(variable, unused);
            }
        }.scan(unit, null);
        return constants;
    }

    private static List<String> qualifiedNames(VariableTree variable, TreePath path) {
        var owners = path.getParentPath().getLeaf() instanceof ClassTree
                ? Stream.iterate(path.getParentPath(), Objects::nonNull, TreePath::getParentPath)
                        .map(TreePath::getLeaf).filter(ClassTree.class::isInstance).map(ClassTree.class::cast)
                        .map(owner -> owner.getSimpleName().toString()).filter(owner -> !owner.isEmpty()).toList()
                : List.<String>of();
        var names = new ArrayList<>(List.of(variable.getName().toString()));
        for (var owner : owners) names.add(owner + "." + names.getLast());
        return names;
    }

    /** The named classes, methods, fields and initializers around a path, outermost first, as {@code Outer.method}. */
    private static String member(TreePath path) {
        var names = Stream.iterate(path, Objects::nonNull, TreePath::getParentPath)
                .flatMap(at -> declaredName(at).stream()).toList().reversed();
        return names.isEmpty() ? "<file>" : String.join(".", names);
    }

    private static Optional<String> declaredName(TreePath at) {
        var inClass = at.getParentPath() != null && at.getParentPath().getLeaf() instanceof ClassTree;
        return switch (at.getLeaf()) {
            case ClassTree type when !type.getSimpleName().isEmpty() -> Optional.of(type.getSimpleName().toString());
            case MethodTree method -> Optional.of(method.getName().toString());
            case VariableTree field when inClass -> Optional.of(field.getName().toString());
            case BlockTree initializer when inClass -> Optional.of(initializer.isStatic() ? "<clinit>" : "<init>");
            default -> Optional.empty();
        };
    }

    /** Each comment holding Sonar's marker, in the member its line starts in: the marker covers the whole line. */
    private static List<Site> sonarMarkerSites(Source source, CompilationUnitTree unit, SourcePositions positions) {
        var text = source.text();
        return comments(text).stream().filter(c -> SONAR_MARKER.matcher(text).region(c.start(), c.end()).find())
                .map(c -> {
                    int lineStart = text.lastIndexOf('\n', c.start()) + 1;
                    while (Character.isWhitespace(text.charAt(lineStart))) lineStart++;
                    return new Site(source.path(), unit.getLineMap().getLineNumber(c.start()), SONAR_MARKER_NAME,
                            member(pathAt(unit, positions, lineStart)));
                })
                .toList();
    }

    /** The innermost tree whose source range holds {@code offset}. */
    private static TreePath pathAt(CompilationUnitTree unit, SourcePositions positions, long offset) {
        var innermost = new TreePath[] {new TreePath(unit)};
        new TreePathScanner<Void, Void>() {
            @Override
            public Void scan(Tree tree, Void unused) {
                if (tree == null || positions.getStartPosition(unit, tree) > offset
                        || positions.getEndPosition(unit, tree) <= offset) {
                    return null;
                }
                innermost[0] = new TreePath(getCurrentPath(), tree);
                return super.scan(tree, unused);
            }
        }.scan(unit, null);
        return innermost[0];
    }

    /** The comments the tree API drops, found past the string, character and text-block literals that may hold one. */
    private static List<Span> comments(String text) {
        var spans = new ArrayList<Span>();
        int i = 0;
        while (i < text.length()) {
            if (text.startsWith("//", i) || text.startsWith("/*", i)) {
                boolean line = text.charAt(i + 1) == '/';
                int close = line ? text.indexOf('\n', i) : text.indexOf("*/", i + 2);
                int end = close < 0 ? text.length() : close + (line ? 0 : 2);
                spans.add(new Span(i, end));
                i = end;
            } else if (text.startsWith("\"\"\"", i)) {
                i = literalEnd(text, i + 3, "\"\"\"");
            } else if (text.charAt(i) == '"' || text.charAt(i) == '\'') {
                i = literalEnd(text, i + 1, String.valueOf(text.charAt(i)));
            } else {
                i++;
            }
        }
        return spans;
    }

    private static int literalEnd(String text, int from, String close) {
        int i = from;
        while (i < text.length() && !text.startsWith(close, i)) i += text.charAt(i) == '\\' ? 2 : 1;
        return Math.min(text.length(), i + close.length());
    }

    private static Map<String, Integer> stored() throws IOException {
        var stored = new TreeMap<String, Integer>();
        for (var line : Files.readAllLines(STORE)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            var fields = line.split(" \\| ", -1);
            assertEquals(4, fields.length, "a store line needs file | suppressed name | enclosing member | count: " + line);
            var key = fields[0] + " | " + fields[1] + " | " + fields[2];
            assertNull(stored.put(key, Integer.parseInt(fields[3])), "a store line is listed twice: " + line);
        }
        return stored;
    }
}
