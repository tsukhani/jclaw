import com.sun.source.tree.AnnotatedTypeTree;
import com.sun.source.tree.ArrayAccessTree;
import com.sun.source.tree.ArrayTypeTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.BreakTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.ContinueTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.EmptyStatementTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ForLoopTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.LabeledStatementTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.PrimitiveTypeTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.SwitchTree;
import com.sun.source.tree.ThrowTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TryTree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.tree.UnionTypeTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WhileLoopTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import javax.lang.model.type.TypeKind;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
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
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The loops {@code /quality}'s Phase 4 turns into streams (JF-1424, the rules in {@code .claude/commands/quality.md}):
 * a C-style index loop stepping by one becomes {@code IntStream.range(…).forEach(…)} when its body does not break,
 * continue, return, throw or assign a local declared outside it, and a for-each loop whose whole body is one add or
 * put into a local collection, one {@code if} that returns, or one counter or total becomes a stream. Each is listed in
 * {@code archunit_store/java-idiom-loops}, seeded with main's loops for JF-1425's sweep, and a loop of those shapes the
 * store does not list fails. The parse has no types, so the shapes are read conservatively: a for-each loop whose call
 * might do I/O or change state, and any loop whose call might throw a checked exception, is never reported, since a
 * false report would cost every change near it a store line. A store line names the member and kind, not a line, and a
 * loop that moves to another member of its file, or with its class to another file, takes its old line's place; a line
 * listing more loops than the source holds passes and is printed, to be pruned by hand.
 */
class JavaIdiomConformanceTest extends UnitTest {

    private static final Path ROOT = Path.of(Play.applicationPath.getAbsolutePath());
    private static final Path STORE = ROOT.resolve("archunit_store").resolve("java-idiom-loops");
    private static final Set<String> KINDS = Set.of("index", "collect", "match", "fold");

    private record Loop(String file, long line, String member, String kind, String idiom) {
        String key() {
            return file + " | " + member + " | " + kind;
        }

        String where() {
            return file + ":" + line + " " + kind + " loop in " + member + ": write " + idiom;
        }
    }

    private record Source(String path, String text) {}

    private record Verdict(List<String> unlisted, List<String> moved, List<String> stale) {}

    @Test
    void everyLoopTheIdiomRulesTurnIntoAStreamIsListed() throws IOException {
        var verdict = judge(Repo.LOOPS, stored());
        for (var line : verdict.moved()) {
            System.out.println(STORE.getFileName() + " names the member or file a loop left; move its line by hand: " + line);
        }
        for (var line : verdict.stale()) {
            System.out.println(STORE.getFileName() + " lists more loops than the source holds; delete the line, or lower"
                    + " its count, by hand: " + line);
        }
        assertEquals(List.of(), verdict.unlisted(), "these loops have a shape /quality's Phase 4 turns into a stream"
                + " (.claude/commands/quality.md), and " + STORE.getFileName() + " does not list them. Write the form each"
                + " names. A loop that must stay one, as one whose body throws a checked exception through a call this"
                + " parse cannot see, gets its line in the store with the reason as a fifth field");
    }

    @Test
    void aLoopAboveItsListedCountFailsUnlessItsKindLeftTheSameFileOrMember() {
        var found = Stream.of(new Loop("a.java", 3, "A.m", "index", "x"), new Loop("a.java", 5, "A.m", "index", "x"),
                new Loop("b.java", 7, "B.renamed", "fold", "y"), new Loop("c.java", 9, "C.n", "match", "z"),
                new Loop("moved/d.java", 2, "D.k", "collect", "w"), new Loop("e.java", 4, "E.p", "collect", "v"))
                .collect(Collectors.groupingBy(Loop::key, TreeMap::new, Collectors.toUnmodifiableList()));
        var stored = new TreeMap<>(Map.of("a.java | A.m | index", 1, "b.java | B.m | fold", 1,
                "c.java | C.other | collect", 1, "d.java | D.k | collect", 1, "e.java | E.p | collect", 3,
                "f.java | F.q | index", 1));

        var verdict = judge(found, stored);

        assertEquals(List.of("a.java:3 index loop in A.m: write x (2 in this member, 1 listed)",
                "a.java:5 index loop in A.m: write x (2 in this member, 1 listed)",
                "c.java:9 match loop in C.n: write z (1 in this member, 0 listed)"), verdict.unlisted());
        assertEquals(List.of("b.java | B.m | fold covers 1 now in b.java | B.renamed | fold",
                "d.java | D.k | collect covers 1 now in moved/d.java | D.k | collect"), verdict.moved());
        assertEquals(List.of("c.java | C.other | collect | 1 (0 in the source)", "e.java | E.p | collect | 3 (1 in the source)",
                "f.java | F.q | index | 1 (0 in the source)"), verdict.stale());
    }

    @Test
    void theScanReportsIndexAndTransformOnlyLoopsAndLeavesEveryOtherLoop() {
        var source = """
                import java.io.IOException;
                import java.nio.file.*;
                import java.util.*;

                class Probe {
                    List<String> field = new ArrayList<>();

                    List<String> index(List<String> items, int n) {
                        var out = new ArrayList<String>();
                        for (int i = 0; i < items.size(); i++) out.add(i + ":" + items.get(i));
                        for (int i = 0; i < items.size(); i++) System.out.println(items.get(i));
                        for (var i = 1; i <= n; i++) out.add("row " + i);
                        for (int i = 0; i < n; i += 2) out.add("even " + i);
                        for (int i = n - 1; i >= 0; i--) out.add("down " + i);
                        for (int i = 0; i < n; i++) { if (i > 3) break; out.add("b" + i); }
                        for (int i = 0; i < n; i++) { if (i == 3) continue; out.add("c" + i); }
                        int total = 0;
                        for (int i = 0; i < n; i++) total += i;
                        for (int i = 0; i < out.size(); i++) out.add("grows");
                        outer:
                        for (int i = 0; i < n; i++) out.add("labeled");
                        return out;
                    }

                    void checked(List<Path> paths) throws IOException {
                        var out = new ArrayList<String>();
                        for (int i = 0; i < paths.size(); i++) out.add(Files.readString(paths.get(i)));
                        for (int i = 0; i < paths.size(); i++) out.add(paths.get(i) + "#" + i);
                    }

                    boolean forEach(List<String> items, List<String> param,
                            com.google.gson.JsonArray array) {
                        var kept = new ArrayList<String>();
                        for (var s : items) if (!s.isBlank()) kept.add(s.strip());
                        var lengths = new LinkedHashMap<String, Integer>();
                        for (var s : items) lengths.put(s, s.length());
                        var grouped = new HashMap<String, List<String>>();
                        for (var s : items) grouped.computeIfAbsent(s.substring(0, 1), _ -> new ArrayList<>()).add(s);
                        var unique = new TreeSet<String>();
                        for (var s : items) unique.addAll(List.of(s.split(",")));
                        int blanks = 0;
                        for (var s : items) if (s.isBlank()) blanks++;
                        long chars = 0;
                        for (var s : items) chars += s.length();
                        double weight = 0;
                        for (var s : items) weight += s.length();
                        for (var s : items) System.out.println(s);
                        for (var s : items) kept.add(save(s));
                        for (var s : items) { kept.add(s); kept.add(s); }
                        for (var s : items) if (!kept.contains(s)) kept.add(s);
                        for (var s : items) if (s.isEmpty()) kept.add(s); else kept.add("-");
                        for (var e : array) kept.add(e.getAsString());
                        for (var s : items) field.add(s);
                        for (var s : items) param.add(s);
                        for (var s : items) if (s.isEmpty()) return true;
                        return false;
                    }

                    String first(List<String> items, String prefix) {
                        for (var s : items) {
                            if (s.startsWith(prefix)) return s;
                        }
                        return null;
                    }

                    String save(String s) {
                        return s;
                    }
                }
                """;
        assertEquals(List.of(
                "10 index Probe.index: IntStream.range(0, items.size()).forEach(i -> …)",
                "11 index Probe.index: a for-each loop over items, or a stream of it: the index only reads its elements",
                "12 index Probe.index: IntStream.rangeClosed(1, n).forEach(i -> …)",
                "28 index Probe.checked: IntStream.range(0, paths.size()).forEach(i -> …)",
                "34 collect Probe.forEach: a stream's filter(…).map(…).toList(), or"
                        + " collect(Collectors.toCollection(ArrayList::new)) when a caller adds to the list; addAll it"
                        + " where the collection already holds elements",
                "36 collect Probe.forEach: a stream's collect(Collectors.toUnmodifiableMap(…)), passing a merge function"
                        + " to keep put's last value, or toMap(…) with that and HashMap::new when a caller adds to the map,"
                        + " LinkedHashMap::new where the order matters, or collect(LinkedHashMap::new,"
                        + " (map, e) -> map.put(…), Map::putAll) where a value may be null; putAll it where the map already"
                        + " holds entries",
                "38 collect Probe.forEach: a stream's collect(Collectors.groupingBy(…)), passing LinkedHashMap::new and"
                        + " a downstream collector where the map's order or its value collections matter",
                "40 collect Probe.forEach: a stream's flatMap(…).collect(Collectors.toUnmodifiableSet()), or"
                        + " Collectors.toCollection(HashSet::new) when a caller adds to the set, LinkedHashSet::new or"
                        + " TreeSet::new where the order matters; addAll it"
                        + " where the collection already holds elements",
                "42 fold Probe.forEach: a stream's filter(…).count()",
                "44 fold Probe.forEach: a stream's mapToLong(…).sum()",
                "55 match Probe.forEach: a stream's anyMatch(…)",
                "60 match Probe.first: a stream's filter(…).findFirst(), with map(…) for a value derived from the element"),
                scan(List.of(new Source("x.java", source))).stream()
                        .sorted(Comparator.comparingLong(Loop::line))
                        .map(loop -> loop.line() + " " + loop.kind() + " " + loop.member() + ": " + loop.idiom())
                        .toList());
    }

    /**
     * The reported loops the store does not cover, those that took the place of a line whose loop left its member or
     * file, and the lines covering more loops than the source holds.
     */
    private static Verdict judge(Map<String, List<Loop>> found, Map<String, Integer> stored) {
        var spare = new TreeMap<String, Integer>();
        for (var line : stored.entrySet()) {
            int left = line.getValue() - found.getOrDefault(line.getKey(), List.of()).size();
            if (left > 0) spare.put(line.getKey(), left);
        }
        var unlisted = new ArrayList<String>();
        var moved = new ArrayList<String>();
        for (var entry : found.entrySet()) {
            var loops = entry.getValue();
            int listed = stored.getOrDefault(entry.getKey(), 0);
            int excess = loops.size() - listed;
            if (excess <= 0) continue;
            var site = loops.getFirst();
            var donors = spare.keySet().stream().filter(line -> {
                var fields = line.split(" \\| ");
                return fields[2].equals(site.kind()) && (fields[0].equals(site.file()) || fields[1].equals(site.member()));
            }).toList();
            if (donors.stream().mapToInt(spare::get).sum() < excess) {
                unlisted.addAll(loops.stream().map(loop -> loop.where() + " (" + loops.size() + " in this member, " + listed
                        + " listed)").toList());
                continue;
            }
            for (var donor : donors) {
                if (excess == 0) break;
                int taken = Math.min(excess, spare.get(donor));
                moved.add(donor + " covers " + taken + " now in " + entry.getKey());
                excess -= taken;
                if (spare.merge(donor, -taken, Integer::sum) == 0) spare.remove(donor);
            }
        }
        var stale = spare.keySet().stream().map(key -> key + " | " + stored.get(key) + " ("
                + found.getOrDefault(key, List.of()).size() + " in the source)").toList();
        return new Verdict(unlisted, moved, stale);
    }

    private static Map<String, Integer> stored() throws IOException {
        var stored = new TreeMap<String, Integer>();
        for (var line : Files.readAllLines(STORE)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            var fields = line.split(" \\| ", 5);
            assertTrue(fields.length == 4 || fields.length == 5,
                    "a store line needs file | member | kind | count, and a reason after a fifth bar if it has one: " + line);
            assertTrue(KINDS.contains(fields[2]), "a store line's kind is one of " + KINDS + ": " + line);
            assertNull(stored.put(fields[0] + " | " + fields[1] + " | " + fields[2], Integer.parseInt(fields[3])),
                    "a store line is listed twice: " + line);
        }
        return stored;
    }

    /** The reported loops under {@code app/} and {@code test/} by store key. */
    private static final class Repo {
        static final Map<String, List<Loop>> LOOPS = scanRepo();
    }

    private static Map<String, List<Loop>> scanRepo() {
        var sources = new ArrayList<Source>();
        try {
            for (var tree : List.of("app", "test")) {
                try (var files = Files.walk(ROOT.resolve(tree))) {
                    for (var file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                        var path = ROOT.relativize(file).toString();
                        if (!path.startsWith("app/com/aspose/")) sources.add(new Source(path, Files.readString(file)));
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return scan(sources).stream().collect(Collectors.groupingBy(Loop::key, TreeMap::new, Collectors.toUnmodifiableList()));
    }

    // Every file is parsed, not only those holding a loop: which methods declare a checked exception is read from all.
    private static List<Loop> scan(List<Source> sources) {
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
        var parsed = new ArrayList<CompilationUnitTree>();
        try {
            task.parse().forEach(parsed::add);
        } catch (IOException e) {
            throw new AssertionError("javac could not read the sources", e);
        }
        var errors = diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).toList();
        assertEquals(List.of(), errors, "a source that does not parse may hide a loop");
        var project = Project.of(parsed);
        return parsed.stream().flatMap(unit -> loops(byUri.get(unit.getSourceFile().toUri()).path(), unit, positions,
                project).stream()).toList();
    }

    private static List<Loop> loops(String file, CompilationUnitTree unit, SourcePositions positions, Project project) {
        var found = new ArrayList<Loop>();
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitForLoop(ForLoopTree loop, Void unused) {
                indexIdiom(loop, getCurrentPath(), project).ifPresent(idiom -> report(loop, "index", idiom));
                return super.visitForLoop(loop, unused);
            }

            @Override
            public Void visitEnhancedForLoop(EnhancedForLoopTree loop, Void unused) {
                forEachIdiom(loop, getCurrentPath(), project).ifPresent(shape -> report(loop, shape.kind(), shape.idiom()));
                return super.visitEnhancedForLoop(loop, unused);
            }

            private void report(Tree loop, String kind, String idiom) {
                found.add(new Loop(file, unit.getLineMap().getLineNumber(positions.getStartPosition(unit, loop)),
                        member(getCurrentPath()), kind, idiom));
            }
        }.scan(unit, null);
        return found;
    }

    /** The form an index loop becomes, if it is one the rules convert: stepping by one, and leaving only at its end. */
    private static Optional<String> indexIdiom(ForLoopTree loop, TreePath path, Project project) {
        if (loop.getInitializer().size() != 1 || !(loop.getInitializer().getFirst() instanceof VariableTree index)
                || index.getInitializer() == null || indexStream(index) == null) {
            return Optional.empty();
        }
        var name = index.getName().toString();
        if (!(loop.getCondition() instanceof BinaryTree condition)
                || condition.getKind() != Tree.Kind.LESS_THAN && condition.getKind() != Tree.Kind.LESS_THAN_EQUAL
                || !isIdentifier(condition.getLeftOperand(), name)
                || loop.getUpdate().size() != 1 || !stepsByOne(loop.getUpdate().getFirst().getExpression(), name)) {
            return Optional.empty();
        }
        var bound = condition.getRightOperand();
        var body = loop.getStatement();
        if (path.getParentPath().getLeaf() instanceof LabeledStatementTree || identifiers(bound).contains(name)
                || body instanceof EmptyStatementTree || body instanceof BlockTree block && block.getStatements().isEmpty()
                || exits(body)) {
            return Optional.empty();
        }
        var scope = Scope.of(path);
        var inner = declaredIn(body);
        // A lambda can neither assign a local of its method nor read one that is not effectively final, and a range
        // is taken once where the loop rereads a bound the body may grow.
        if (assignedNames(body).stream().anyMatch(n -> !inner.contains(n) && scope.declared().contains(n))
                || capturesReassigned(body, inner, scope, Set.of(name)) || changesSize(body, rootName(bound))
                || mayThrowChecked(body, path, project)) {
            return Optional.empty();
        }
        var elements = elementOnlyReceiver(body, name, bound);
        if (elements != null && index.getInitializer() instanceof LiteralTree from && Objects.equals(from.getValue(), 0)
                && condition.getKind() == Tree.Kind.LESS_THAN) {
            return Optional.of("a for-each loop over " + elements + ", or a stream of it: the index only reads its elements");
        }
        return Optional.of(indexStream(index) + "." + (condition.getKind() == Tree.Kind.LESS_THAN ? "range" : "rangeClosed")
                + "(" + index.getInitializer() + ", " + bound + ").forEach(" + name + " -> …)");
    }

    /** IntStream or LongStream for an int or long index, declared so or as {@code var} over a literal. */
    private static String indexStream(VariableTree index) {
        var kind = index.getType() instanceof PrimitiveTypeTree primitive ? primitive.getPrimitiveTypeKind()
                : isVar(index.getType()) && index.getInitializer() instanceof LiteralTree literal
                        ? switch (literal.getKind()) {
                            case INT_LITERAL -> TypeKind.INT;
                            case LONG_LITERAL -> TypeKind.LONG;
                            default -> null;
                        }
                        : null;
        return switch (kind) {
            case INT -> "IntStream";
            case LONG -> "LongStream";
            case null, default -> null;
        };
    }

    // Index loops stepping by more than one stay loops (JF-1331): IntStream.iterate says the header in more words.
    private static boolean stepsByOne(ExpressionTree update, String name) {
        return switch (update) {
            case UnaryTree u when (u.getKind() == Tree.Kind.POSTFIX_INCREMENT || u.getKind() == Tree.Kind.PREFIX_INCREMENT)
                    && isIdentifier(u.getExpression(), name) -> true;
            case CompoundAssignmentTree c when c.getKind() == Tree.Kind.PLUS_ASSIGNMENT && isIdentifier(c.getVariable(), name)
                    && c.getExpression() instanceof LiteralTree step && Objects.equals(step.getValue(), 1) -> true;
            default -> false;
        };
    }

    /** {@code r} when the body uses the index only to read {@code r.get(i)} up to {@code r.size()}, or {@code r[i]} up to {@code r.length}. */
    private static String elementOnlyReceiver(StatementTree body, String index, ExpressionTree bound) {
        String receiver;
        boolean array;
        if (bound instanceof MethodInvocationTree call && call.getArguments().isEmpty()
                && call.getMethodSelect() instanceof MemberSelectTree select && select.getIdentifier().contentEquals("size")) {
            receiver = select.getExpression().toString();
            array = false;
        } else if (bound instanceof MemberSelectTree select && select.getIdentifier().contentEquals("length")) {
            receiver = select.getExpression().toString();
            array = true;
        } else {
            return null;
        }
        var reads = new int[1];
        var otherUses = new int[1];
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitArrayAccess(ArrayAccessTree access, Void unused) {
                if (array && isIdentifier(access.getIndex(), index) && access.getExpression().toString().equals(receiver)) {
                    reads[0]++;
                    return scan(access.getExpression(), null);
                }
                return super.visitArrayAccess(access, unused);
            }

            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                if (!array && methodName(call).equals("get") && call.getArguments().size() == 1
                        && isIdentifier(call.getArguments().getFirst(), index)
                        && call.getMethodSelect() instanceof MemberSelectTree select
                        && select.getExpression().toString().equals(receiver)) {
                    reads[0]++;
                    return scan(select.getExpression(), null);
                }
                return super.visitMethodInvocation(call, unused);
            }

            // an element written through the index needs the index
            @Override
            public Void visitAssignment(AssignmentTree assignment, Void unused) {
                if (assignment.getVariable() instanceof ArrayAccessTree) otherUses[0]++;
                return super.visitAssignment(assignment, unused);
            }

            @Override
            public Void visitCompoundAssignment(CompoundAssignmentTree assignment, Void unused) {
                if (assignment.getVariable() instanceof ArrayAccessTree) otherUses[0]++;
                return super.visitCompoundAssignment(assignment, unused);
            }

            @Override
            public Void visitUnary(UnaryTree unary, Void unused) {
                if (isStep(unary) && unary.getExpression() instanceof ArrayAccessTree) otherUses[0]++;
                return super.visitUnary(unary, unused);
            }

            @Override
            public Void visitIdentifier(IdentifierTree id, Void unused) {
                if (id.getName().contentEquals(index)) otherUses[0]++;
                return null;
            }
        }.scan(body, null);
        return reads[0] > 0 && otherUses[0] == 0 ? receiver : null;
    }

    private static final Set<String> SIZE_CHANGING = Set.of("add", "addAll", "addFirst", "addLast", "remove",
            "removeAll", "removeIf", "removeFirst", "removeLast", "retainAll", "clear", "insert", "delete",
            "deleteCharAt", "append", "setLength", "put", "putAll", "putIfAbsent", "offer", "poll", "push", "pop");

    /** Whether the body may change the size of what the bound reads: a call that does, on it or on no receiver. */
    private static boolean changesSize(StatementTree body, String boundRoot) {
        var found = new boolean[1];
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                if (SIZE_CHANGING.contains(methodName(call))) {
                    var receiver = call.getMethodSelect() instanceof MemberSelectTree select ? rootName(select.getExpression()) : null;
                    if (receiver == null || receiver.equals(boundRoot)) found[0] = true;
                }
                return super.visitMethodInvocation(call, unused);
            }
        }.scan(body, null);
        return found[0];
    }

    /** Whether the body leaves the loop before its end: a break or continue aimed at it or past it, a return or a throw. */
    private static boolean exits(StatementTree body) {
        var labels = new HashSet<String>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitLabeledStatement(LabeledStatementTree labeled, Void unused) {
                labels.add(labeled.getLabel().toString());
                return super.visitLabeledStatement(labeled, unused);
            }
        }.scan(body, null);
        var exits = new boolean[1];
        // {loops, switches} between the statement and the body: a plain break leaves the innermost of either, a plain
        // continue the innermost loop
        new TreeScanner<Void, int[]>() {
            @Override
            public Void visitBreak(BreakTree jump, int[] depth) {
                if (jump.getLabel() == null ? depth[0] + depth[1] == 0 : !labels.contains(jump.getLabel().toString())) {
                    exits[0] = true;
                }
                return null;
            }

            @Override
            public Void visitContinue(ContinueTree jump, int[] depth) {
                if (jump.getLabel() == null ? depth[0] == 0 : !labels.contains(jump.getLabel().toString())) exits[0] = true;
                return null;
            }

            @Override
            public Void visitReturn(ReturnTree ret, int[] depth) {
                exits[0] = true;
                return null;
            }

            @Override
            public Void visitThrow(ThrowTree thrown, int[] depth) {
                exits[0] = true;
                return null;
            }

            @Override
            public Void visitForLoop(ForLoopTree loop, int[] depth) {
                return super.visitForLoop(loop, new int[] {depth[0] + 1, depth[1]});
            }

            @Override
            public Void visitEnhancedForLoop(EnhancedForLoopTree loop, int[] depth) {
                return super.visitEnhancedForLoop(loop, new int[] {depth[0] + 1, depth[1]});
            }

            @Override
            public Void visitWhileLoop(WhileLoopTree loop, int[] depth) {
                return super.visitWhileLoop(loop, new int[] {depth[0] + 1, depth[1]});
            }

            @Override
            public Void visitDoWhileLoop(DoWhileLoopTree loop, int[] depth) {
                return super.visitDoWhileLoop(loop, new int[] {depth[0] + 1, depth[1]});
            }

            @Override
            public Void visitSwitch(SwitchTree choice, int[] depth) {
                return super.visitSwitch(choice, new int[] {depth[0], depth[1] + 1});
            }

            @Override
            public Void visitLambdaExpression(LambdaExpressionTree lambda, int[] depth) {
                return null;
            }

            @Override
            public Void visitClass(ClassTree type, int[] depth) {
                return null;
            }
        }.scan(body, new int[2]);
        return exits[0];
    }

    private static final Set<String> SETS = Set.of("Set", "HashSet", "LinkedHashSet", "TreeSet", "SortedSet",
            "NavigableSet", "SequencedSet", "EnumSet");
    private static final Set<String> COLLECTIONS = Stream.concat(SETS.stream(),
            Stream.of("Collection", "SequencedCollection", "List", "ArrayList", "LinkedList"))
            .collect(Collectors.toUnmodifiableSet());
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap", "SortedMap",
            "NavigableMap", "SequencedMap", "EnumMap");
    // Not a Collection, so no stream() to call; a queue is often a work list the loop refills.
    private static final Set<String> NOT_STREAMED = Set.of("JsonArray", "Iterable", "Path", "DirectoryStream",
            "ResultSet", "Enumeration", "NodeList", "Deque", "ArrayDeque", "Queue", "PriorityQueue", "BlockingQueue");

    private record Collect(List<MethodInvocationTree> calls, String idiom) {}

    private record Shape(String kind, String idiom) {}

    /** The kind and form of a for-each loop the rules turn into a stream: one add or put, one return, one total. */
    private static Optional<Shape> forEachIdiom(EnhancedForLoopTree loop, TreePath path, Project project) {
        var whole = single(loop.getStatement());
        var branch = whole instanceof IfTree test && test.getElseStatement() == null ? test : null;
        var statement = branch == null ? whole : single(branch.getThenStatement());
        var tested = branch != null;
        var scope = Scope.of(path);
        var element = loop.getVariable().getName().toString();
        Shape shape;
        String total = null;
        List<MethodInvocationTree> collector = List.of();
        switch (statement) {
            case ReturnTree ret -> shape = new Shape("match", matchIdiom(ret, tested, element));
            case ExpressionStatementTree expression when expression.getExpression() instanceof MethodInvocationTree call
                    && collect(call, scope, tested) instanceof Collect gathered -> {
                collector = gathered.calls();
                shape = new Shape("collect", gathered.idiom());
            }
            case ExpressionStatementTree expression when foldTarget(expression.getExpression()) instanceof String local
                    && foldIdiom(expression.getExpression(), scope.localType(local), tested) instanceof String fold -> {
                total = local;
                shape = new Shape("fold", fold);
            }
            case null, default -> {
                return Optional.empty();
            }
        }
        var body = loop.getStatement();
        var target = total != null ? total : collector.isEmpty() ? null : rootName(collector.getLast().getMethodSelect());
        var allowed = total == null ? Set.<String>of() : Set.of(total);
        var exempt = new HashSet<>(allowed);
        exempt.add(element);
        // The target read anywhere else in the body, as in if (!out.contains(x)) out.add(x), sees the loop's own work.
        if (path.getParentPath().getLeaf() instanceof LabeledStatementTree || !streamed(loop.getExpression(), scope)
                || assignsAnything(body, allowed) || capturesReassigned(body, declaredIn(body), scope, exempt)
                || sideEffect(body, collector) || target != null && occurrences(body, target) > 1
                || target != null && target.equals(rootName(loop.getExpression())) || mayThrowChecked(body, path, project)) {
            return Optional.empty();
        }
        return Optional.of(shape);
    }

    private static StatementTree single(StatementTree statement) {
        if (statement instanceof BlockTree block) return block.getStatements().size() == 1 ? block.getStatements().getFirst() : null;
        return statement;
    }

    private static String matchIdiom(ReturnTree ret, boolean tested, String element) {
        var value = ret.getExpression();
        if (!tested) return "a stream's findFirst()";
        if (value instanceof LiteralTree literal && Boolean.FALSE.equals(literal.getValue())) {
            return "a stream's noneMatch(…) or allMatch(…)";
        }
        if (value == null || !identifiers(value).contains(element)) return "a stream's anyMatch(…)";
        return "a stream's filter(…).findFirst(), with map(…) for a value derived from the element";
    }

    /**
     * The stream that replaces one add or put into a local collection, with the calls that make it:
     * {@code out.add(x)}, {@code out.addAll(xs)}, {@code map.put(k, v)} or {@code map.computeIfAbsent(k, …).add(v)}.
     */
    private static Collect collect(MethodInvocationTree call, Scope scope, boolean tested) {
        if (!(call.getMethodSelect() instanceof MemberSelectTree select)) return null;
        var method = select.getIdentifier().toString();
        var arguments = call.getArguments().size();
        var filter = tested ? "filter(…)." : "";
        if (method.equals("add") && arguments == 1 && select.getExpression() instanceof MethodInvocationTree grouped
                && methodName(grouped).equals("computeIfAbsent") && grouped.getArguments().size() == 2
                && grouped.getMethodSelect() instanceof MemberSelectTree groupedSelect
                && groupedSelect.getExpression() instanceof IdentifierTree map
                && MAPS.contains(Objects.toString(scope.localType(map.getName().toString())))) {
            return new Collect(List.of(call, grouped), "a stream's " + filter + "collect(Collectors.groupingBy(…)), passing"
                    + " LinkedHashMap::new and a downstream collector where the map's order or its value collections matter");
        }
        // Only a plain local: a field or parameter is state the loop changes for others.
        if (!(select.getExpression() instanceof IdentifierTree receiver)) return null;
        var type = Objects.toString(scope.localType(receiver.getName().toString()));
        var gather = (SETS.contains(type) ? ".collect(Collectors.toUnmodifiableSet()), or Collectors.toCollection(HashSet::new)"
                + " when a caller adds to the set, LinkedHashSet::new or TreeSet::new where the order matters"
                : ".toList(), or collect(Collectors.toCollection(ArrayList::new))"
                + " when a caller adds to the list") + "; addAll it where the collection already holds elements";
        if (COLLECTIONS.contains(type) && method.equals("add") && arguments == 1) {
            return new Collect(List.of(call), "a stream's " + filter + "map(…)" + gather);
        }
        if (COLLECTIONS.contains(type) && method.equals("addAll") && arguments == 1) {
            return new Collect(List.of(call), "a stream's " + filter + "flatMap(…)" + gather);
        }
        if (MAPS.contains(type) && method.equals("put") && arguments == 2) {
            return new Collect(List.of(call), "a stream's " + filter + "collect(Collectors.toUnmodifiableMap(…)), passing"
                    + " a merge function to keep put's last value, or toMap(…) with that and HashMap::new when a caller adds"
                    + " to the map, LinkedHashMap::new where the order matters, or collect(LinkedHashMap::new,"
                    + " (map, e) -> map.put(…), Map::putAll) where a value may be null;"
                    + " putAll it where the map already holds entries");
        }
        return null;
    }

    /** The local a {@code ++}, {@code --} or {@code +=} statement folds into, or null. */
    private static String foldTarget(ExpressionTree expression) {
        return switch (expression) {
            case UnaryTree step when isStep(step) && step.getExpression() instanceof IdentifierTree id -> id.getName().toString();
            case CompoundAssignmentTree sum when sum.getKind() == Tree.Kind.PLUS_ASSIGNMENT
                    && sum.getVariable() instanceof IdentifierTree id -> id.getName().toString();
            default -> null;
        };
    }

    /**
     * The stream that replaces a fold into a plain local of this type, or null: a float or double total stays a
     * loop, since DoubleStream.sum() compensates for rounding where the loop does not, so the total would differ.
     */
    private static String foldIdiom(ExpressionTree expression, String type, boolean tested) {
        var filter = tested ? "filter(…)." : "";
        if (expression instanceof UnaryTree) {
            return Set.of("int", "long").contains(Objects.toString(type)) ? "a stream's " + filter + "count()" : null;
        }
        return switch (String.valueOf(type)) {
            case "int" -> "a stream's " + filter + "mapToInt(…).sum()";
            case "long" -> "a stream's " + filter + "mapToLong(…).sum()";
            case "String" -> "a stream's " + filter + "map(…) and collect(Collectors.joining())";
            default -> null;
        };
    }

    private static boolean streamed(ExpressionTree iterable, Scope scope) {
        if (iterable instanceof MethodInvocationTree call) {
            return !Set.of("getAsJsonArray", "newDirectoryStream").contains(methodName(call));
        }
        if (iterable instanceof IdentifierTree id) {
            var type = scope.anyType(id.getName().toString());
            return type != null && !NOT_STREAMED.contains(type);
        }
        return true;
    }

    // First words of method names that change state or do I/O. A for-each loop calling one is no transform (the rule
    // keeps such a loop), and with no types this name is all the parse has to go on.
    private static final Set<String> SIDE_EFFECT_VERBS = Set.of("add", "put", "remove", "clear", "set", "offer", "poll",
            "push", "pop", "append", "insert", "delete", "save", "persist", "store", "write", "print", "println", "printf",
            "log", "info", "warn", "error", "debug", "trace", "record", "send", "post", "patch", "publish", "emit", "notify",
            "signal", "fire", "register", "unregister", "upload", "download", "request", "cancel", "evict", "flush", "close",
            "start", "stop", "run", "execute", "submit", "schedule", "kill", "destroy", "release", "acquire", "lock",
            "unlock", "open", "connect", "disconnect", "increment", "decrement", "reset", "mark", "touch", "update",
            "upsert", "create", "merge", "compute", "enqueue", "refresh", "reload", "sync", "commit", "rollback", "read",
            "load", "fetch", "query", "search", "find", "count", "exists", "install", "uninstall", "spawn", "launch",
            "invoke", "call", "handle", "process", "await", "sleep", "join", "next", "ensure", "track", "dispatch", "drain",
            "consume", "attach", "detach", "bind", "grant", "revoke", "seed", "move", "rename", "import", "export", "accept",
            "sort", "shuffle", "fill", "swap", "reverse", "interrupt", "wait", "countDown", "getAndIncrement",
            "getAndDecrement", "getAndAdd", "getAndSet");
    private static final Set<String> SIDE_EFFECT_RECEIVERS = Set.of("Files", "EventLogger", "Logger", "System", "Thread",
            "JPA", "Tx", "SeparateTx", "Fixtures");

    /** Whether a call in the body, bar the collector's own, looks like it changes state or does I/O. */
    private static boolean sideEffect(StatementTree body, List<MethodInvocationTree> collector) {
        var found = new boolean[1];
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                var name = methodName(call);
                var receiver = call.getMethodSelect() instanceof MemberSelectTree select
                        && select.getExpression() instanceof IdentifierTree id ? id.getName().toString() : "";
                // FunctionalTest's GET, POST, PUT and DELETE send a request.
                if (!collector.contains(call) && (SIDE_EFFECT_VERBS.contains(firstWord(name))
                        || SIDE_EFFECT_VERBS.contains(name) || SIDE_EFFECT_RECEIVERS.contains(receiver)
                        || name.equals(name.toUpperCase()))) {
                    found[0] = true;
                }
                return super.visitMethodInvocation(call, unused);
            }
        }.scan(body, null);
        return found[0];
    }

    private static String firstWord(String name) {
        int end = 0;
        while (end < name.length() && Character.isLowerCase(name.charAt(end))) end++;
        return name.substring(0, end);
    }

    /** Whether the body assigns anything, a field or an array element included, bar the {@code allowed} locals. */
    private static boolean assignsAnything(StatementTree body, Set<String> allowed) {
        var found = new boolean[1];
        new OwnCode() {
            private void target(ExpressionTree variable) {
                if (!(variable instanceof IdentifierTree id && allowed.contains(id.getName().toString()))) found[0] = true;
            }

            @Override
            public Void visitAssignment(AssignmentTree assignment, Void unused) {
                target(assignment.getVariable());
                return super.visitAssignment(assignment, unused);
            }

            @Override
            public Void visitCompoundAssignment(CompoundAssignmentTree assignment, Void unused) {
                target(assignment.getVariable());
                return super.visitCompoundAssignment(assignment, unused);
            }

            @Override
            public Void visitUnary(UnaryTree unary, Void unused) {
                if (isStep(unary)) target(unary.getExpression());
                return super.visitUnary(unary, unused);
            }
        }.scan(body, null);
        return found[0];
    }

    /** Whether the body reads a local of its method that is not effectively final, which a lambda cannot capture. */
    private static boolean capturesReassigned(StatementTree body, Set<String> inner, Scope scope, Set<String> exempt) {
        return identifiers(body).stream().anyMatch(n -> !inner.contains(n) && !exempt.contains(n)
                && scope.declared().contains(n) && scope.reassigned().contains(n));
    }

    private static final Set<String> UNCHECKED = Set.of("RuntimeException", "IllegalArgumentException",
            "IllegalStateException", "UnsupportedOperationException", "NullPointerException", "IndexOutOfBoundsException",
            "ArrayIndexOutOfBoundsException", "StringIndexOutOfBoundsException", "NumberFormatException",
            "ClassCastException", "ArithmeticException", "NoSuchElementException", "ConcurrentModificationException",
            "UncheckedIOException", "DateTimeException", "DateTimeParseException", "JsonParseException",
            "JsonSyntaxException", "JsonIOException", "PatternSyntaxException", "SecurityException", "ArrayStoreException",
            "NegativeArraySizeException", "PersistenceException", "CompletionException", "CancellationException",
            "RejectedExecutionException", "InvalidPathException", "IllegalMonitorStateException");
    // JDK methods whose functional interface throws no checked exception, so a loop in their lambda cannot throw one.
    private static final Set<String> PLAIN_LAMBDA_TAKERS = Set.of("forEach", "forEachOrdered", "map", "filter",
            "flatMap", "mapToInt", "mapToLong", "mapToDouble", "mapToObj", "mapMulti", "anyMatch", "allMatch", "noneMatch",
            "reduce", "collect", "sorted", "peek", "takeWhile", "dropWhile", "removeIf", "replaceAll", "computeIfAbsent",
            "computeIfPresent", "compute", "merge", "ifPresent", "ifPresentOrElse", "orElseGet", "thenApply", "thenAccept",
            "thenCompose", "thenRun", "thenCombine", "whenComplete", "handle", "exceptionally", "supplyAsync", "runAsync",
            "comparing", "thenComparing", "toMap", "groupingBy", "iterate", "generate", "sort", "inOwnTransaction",
            "afterCommit", "afterCompletion", "execute", "startVirtualThread", "unstarted", "scheduleAtFixedRate",
            "scheduleWithFixedDelay", "newThread");
    private static final Set<String> PLAIN_FUNCTIONAL_TYPES = Set.of("Runnable", "Supplier", "Consumer", "BiConsumer",
            "Function", "BiFunction", "Predicate", "BiPredicate", "UnaryOperator", "BinaryOperator", "IntFunction",
            "IntPredicate", "IntConsumer", "IntUnaryOperator", "ToIntFunction", "ToLongFunction", "ToDoubleFunction",
            "Comparator", "BooleanSupplier", "IntSupplier", "LongSupplier");
    // Library methods that may throw a checked exception whatever the project declares under the name: I/O, blocking
    // waits, reflection, JDBC, and names such as get() and run() a Future or a throwing interface also carries.
    private static final Set<String> LIBRARY_THROWING = Set.of("close", "read", "readLine", "readAllBytes",
            "readNBytes", "readString", "readAllLines", "write", "writeString", "flush", "transferTo", "await", "sleep",
            "take", "call", "invoke", "invokeAll", "invokeAny", "newInstance", "forName", "getMethod", "getDeclaredMethod",
            "getDeclaredField", "getField", "getDeclaredConstructor", "getConstructor", "toURI", "toURL", "connect", "send",
            "accept", "copy", "move", "createDirectories", "createDirectory", "createFile", "createTempFile",
            "createTempDirectory", "walk", "newInputStream", "newOutputStream", "newBufferedReader", "newBufferedWriter",
            "newDirectoryStream", "getInputStream", "getOutputStream", "getResponseCode", "openConnection", "openStream",
            "execute", "executeQuery", "executeUpdate", "prepareStatement", "createStatement", "getConnection", "commit",
            "rollback", "waitFor", "start", "exec", "acquire", "lockInterruptibly", "poll", "offer", "parse", "load",
            "store", "getCanonicalPath", "getCanonicalFile", "toRealPath", "register", "join", "run", "apply", "get");
    private static final Set<String> LIBRARY_PLAIN = Set.of("size", "length", "isEmpty", "isBlank", "contains",
            "containsKey", "containsValue", "equals", "equalsIgnoreCase", "hashCode", "toString", "valueOf", "of",
            "ofEntries", "entry", "copyOf", "asList", "format", "formatted", "getFirst", "getLast", "substring", "charAt",
            "repeat", "strip", "stripLeading", "stripTrailing", "trim", "split", "startsWith", "endsWith", "indexOf",
            "lastIndexOf", "replace", "toLowerCase", "toUpperCase", "matches", "min", "max", "abs", "floorMod", "floorDiv",
            "clamp", "parseInt", "parseLong", "parseDouble", "parseBoolean", "stream", "toList", "toArray", "keySet",
            "values", "entrySet", "getKey", "getValue", "getOrDefault", "add", "addAll", "set", "remove", "removeIf",
            "clear", "putIfAbsent", "computeIfAbsent", "merge", "putAll", "getAsString", "getAsInt", "getAsLong",
            "getAsDouble", "getAsBoolean", "getAsJsonObject", "getAsJsonArray", "getAsJsonPrimitive", "has", "addProperty",
            "isJsonNull", "isJsonObject", "isJsonArray", "isJsonPrimitive", "incrementAndGet", "getAndIncrement",
            "decrementAndGet", "addAndGet", "getAndAdd", "getAndSet", "compareAndSet", "countDown", "getCount",
            "requireNonNull", "toCharArray", "chars", "getClass", "getName", "getSimpleName", "ordinal", "name", "compareTo",
            "isPresent", "orElse", "ifPresent", "map", "filter", "flatMap", "collect", "forEach", "anyMatch", "allMatch",
            "noneMatch", "count", "sum", "findFirst", "findAny", "distinct", "limit", "skip", "boxed", "mapToObj",
            "mapToInt", "range", "rangeClosed", "joining", "toSet", "toMap", "groupingBy", "sorted", "reversed", "iterator",
            "hasNext", "next", "nanoTime", "currentTimeMillis", "ofMillis", "ofSeconds", "ofMinutes", "plus", "minus",
            "plusSeconds", "plusMillis", "minusSeconds", "toMillis", "getSeconds", "isBefore", "isAfter", "now",
            "randomUUID", "nextInt", "nextLong", "nextDouble", "nextBoolean", "submit", "complete", "isDone", "fail");
    // Every other Files method throws IOException.
    private static final Set<String> FILES_PLAIN = Set.of("exists", "notExists", "isDirectory", "isRegularFile",
            "isReadable", "isWritable", "isExecutable", "isSymbolicLink");
    private static final Set<String> CONSTRUCTED_PLAIN = Set.of("ArrayList", "LinkedList", "HashMap", "LinkedHashMap",
            "TreeMap", "HashSet", "LinkedHashSet", "TreeSet", "ArrayDeque", "ConcurrentHashMap", "ConcurrentLinkedQueue",
            "CopyOnWriteArrayList", "LinkedBlockingQueue", "ArrayBlockingQueue", "PriorityQueue", "EnumMap",
            "IdentityHashMap", "BitSet", "StringBuilder", "StringJoiner", "String", "Object", "AtomicInteger",
            "AtomicLong", "AtomicBoolean", "AtomicReference", "CountDownLatch", "CyclicBarrier", "Semaphore",
            "ReentrantLock", "Thread", "Random", "BigDecimal", "BigInteger", "JsonObject", "JsonArray", "JsonPrimitive",
            "Gson", "GsonBuilder", "File", "CompletableFuture", "ByteArrayOutputStream", "ByteArrayInputStream",
            "StringWriter");

    /**
     * Whether the body may throw a checked exception, which a lambda's body may not: the loop sits where one can
     * escape (a {@code throws} clause, a catch of a checked type, a lambda whose interface may throw) and the body calls
     * a method or constructor that may throw one, judged by name for want of types.
     */
    private static boolean mayThrowChecked(StatementTree body, TreePath loopPath, Project project) {
        if (!checkedContext(loopPath)) return false;
        var found = new boolean[1];
        new OwnCode() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                if (project.mayThrow(call)) found[0] = true;
                return super.visitMethodInvocation(call, unused);
            }

            @Override
            public Void visitNewClass(NewClassTree created, Void unused) {
                if (project.mayThrow(created)) found[0] = true;
                return super.visitNewClass(created, unused);
            }
        }.scan(body, null);
        return found[0];
    }

    private static boolean checkedContext(TreePath loopPath) {
        Tree previous = loopPath.getLeaf();
        for (var at = loopPath.getParentPath(); at != null; previous = at.getLeaf(), at = at.getParentPath()) {
            var child = previous;
            switch (at.getLeaf()) {
                case TryTree attempt when attempt.getBlock() == child -> {
                    if (attempt.getCatches().stream().anyMatch(c -> exceptionNames(c.getParameter().getType()).stream()
                            .anyMatch(JavaIdiomConformanceTest::checked))) {
                        return true;
                    }
                }
                case LambdaExpressionTree lambda -> {
                    return !plainLambda(lambda, at);
                }
                case MethodTree method -> {
                    return method.getThrows().stream().flatMap(t -> exceptionNames(t).stream())
                            .anyMatch(JavaIdiomConformanceTest::checked);
                }
                case ClassTree _ -> {
                    return false;
                }
                default -> { }
            }
        }
        return false;
    }

    private static boolean plainLambda(LambdaExpressionTree lambda, TreePath at) {
        var parent = at.getParentPath().getLeaf();
        if (parent instanceof MethodInvocationTree call && call.getArguments().contains(lambda)) {
            var name = methodName(call);
            // Tx.run and SeparateTx.run take a Runnable for a block lambda that returns no value, F.Function0 otherwise.
            return PLAIN_LAMBDA_TAKERS.contains(name) || name.equals("run")
                    && call.getMethodSelect() instanceof MemberSelectTree select
                    && Set.of("Tx", "SeparateTx").contains(select.getExpression().toString())
                    && lambda.getBody() instanceof BlockTree block && !returnsValue(block);
        }
        return parent instanceof VariableTree variable
                && PLAIN_FUNCTIONAL_TYPES.contains(Objects.toString(simpleTypeName(variable.getType())));
    }

    private static boolean returnsValue(BlockTree block) {
        var found = new boolean[1];
        new OwnCode() {
            @Override
            public Void visitReturn(ReturnTree ret, Void unused) {
                if (ret.getExpression() != null) found[0] = true;
                return null;
            }
        }.scan(block, null);
        return found[0];
    }

    private static boolean checked(String exception) {
        return !UNCHECKED.contains(exception) && !exception.endsWith("Error");
    }

    private static List<String> exceptionNames(Tree type) {
        if (type instanceof UnionTypeTree union) {
            return union.getTypeAlternatives().stream().map(t -> Objects.toString(simpleTypeName(t))).toList();
        }
        return List.of(Objects.toString(simpleTypeName(type)));
    }

    /** Scans the code a loop body runs itself: a lambda or a nested class runs in a context of its own. */
    private static class OwnCode extends TreeScanner<Void, Void> {
        @Override
        public Void visitLambdaExpression(LambdaExpressionTree lambda, Void unused) {
            return null;
        }

        @Override
        public Void visitClass(ClassTree type, Void unused) {
            return null;
        }
    }

    /** Scans into lambdas but not nested classes, whose names are their own. */
    private static class OutsideClasses extends TreeScanner<Void, Void> {
        @Override
        public Void visitClass(ClassTree type, Void unused) {
            return null;
        }
    }

    /** The method and class names {@code app/} and {@code test/} declare, and those declaring a checked exception. */
    private record Project(Set<String> methods, Set<String> throwingMethods, Set<String> classes,
                           Set<String> throwingConstructors) {

        static Project of(List<CompilationUnitTree> units) {
            var project = new Project(new HashSet<>(), new HashSet<>(), new HashSet<>(), new HashSet<>());
            for (var unit : units) {
                new TreeScanner<Void, String>() {
                    @Override
                    public Void visitClass(ClassTree type, String owner) {
                        project.classes().add(type.getSimpleName().toString());
                        return super.visitClass(type, type.getSimpleName().toString());
                    }

                    @Override
                    public Void visitMethod(MethodTree method, String owner) {
                        var throwing = method.getThrows().stream().flatMap(t -> exceptionNames(t).stream())
                                .anyMatch(JavaIdiomConformanceTest::checked);
                        var name = method.getName().toString();
                        if (name.equals("<init>") && throwing) project.throwingConstructors().add(owner);
                        if (!name.equals("<init>")) project.methods().add(name);
                        if (!name.equals("<init>") && throwing) project.throwingMethods().add(name);
                        return super.visitMethod(method, owner);
                    }
                }.scan(unit, "");
            }
            return project;
        }

        boolean mayThrow(MethodInvocationTree call) {
            var name = methodName(call);
            var arguments = call.getArguments().size();
            var receiver = call.getMethodSelect() instanceof MemberSelectTree select ? select.getExpression().toString() : "";
            if (receiver.equals("Files")) return !FILES_PLAIN.contains(name);
            if (throwingMethods.contains(name)) return true;
            // String.join, get(key) on a map or list and put(key, value) on a map throw nothing; Thread.join,
            // Future.get and BlockingQueue.put do.
            if (name.equals("join") && receiver.equals("String") || name.equals("get") && arguments == 1
                    || name.equals("put") && arguments == 2) {
                return false;
            }
            if (LIBRARY_THROWING.contains(name)) return true;
            return !(name.startsWith("assert") || LIBRARY_PLAIN.contains(name) || methods.contains(name));
        }

        boolean mayThrow(NewClassTree created) {
            var name = Objects.toString(simpleTypeName(created.getIdentifier()));
            if (throwingConstructors.contains(name)) return true;
            return !(created.getClassBody() != null || classes.contains(name) || CONSTRUCTED_PLAIN.contains(name)
                    || name.endsWith("Exception") || name.endsWith("Error"));
        }
    }

    /**
     * The method, initializer or field around a loop: every name declared in it, those assigned after their
     * declaration (so not effectively final), and the declared types of its names, its plain locals and the fields of
     * the classes around it.
     */
    private record Scope(Set<String> declared, Set<String> reassigned, Map<String, Set<String>> types,
                         Map<String, Set<String>> localTypes, Map<String, Set<String>> fieldTypes) {

        static Scope of(TreePath path) {
            var member = Stream.iterate(path, p -> p.getParentPath() != null, TreePath::getParentPath)
                    .filter(p -> p.getParentPath().getLeaf() instanceof ClassTree).findFirst().orElseThrow();
            var reassigned = new HashSet<>(assignedNames(member.getLeaf()));
            var types = new HashMap<String, Set<String>>();
            var localTypes = new HashMap<String, Set<String>>();
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitVariable(VariableTree variable, Void unused) {
                    var name = variable.getName().toString();
                    var type = Objects.toString(declaredType(variable));
                    types.computeIfAbsent(name, _ -> new HashSet<>()).add(type);
                    var parent = getCurrentPath().getParentPath().getLeaf();
                    if (parent instanceof BlockTree || parent instanceof CaseTree) {
                        if (variable.getInitializer() == null) reassigned.add(name);
                        localTypes.computeIfAbsent(name, _ -> new HashSet<>()).add(type);
                    }
                    return super.visitVariable(variable, unused);
                }

                @Override
                public Void visitClass(ClassTree type, Void unused) {
                    return null;
                }
            }.scan(member, null);
            var fieldTypes = Stream.iterate(member.getParentPath(), Objects::nonNull, TreePath::getParentPath)
                    .map(TreePath::getLeaf).filter(ClassTree.class::isInstance).map(ClassTree.class::cast)
                    .flatMap(type -> type.getMembers().stream()).filter(VariableTree.class::isInstance)
                    .map(VariableTree.class::cast)
                    .collect(Collectors.groupingBy(field -> field.getName().toString(),
                            Collectors.mapping(field -> Objects.toString(declaredType(field)), Collectors.toUnmodifiableSet())));
            return new Scope(declaredIn(member.getLeaf()), reassigned, types, localTypes, fieldTypes);
        }

        /** The one type the plain locals of this name are declared with, or null. */
        String localType(String name) {
            return only(localTypes.get(name));
        }

        /** The one type the locals and parameters of this name, or failing those its fields, are declared with. */
        String anyType(String name) {
            return only(declared.contains(name) ? types.get(name) : fieldTypes.get(name));
        }

        private static String only(Set<String> types) {
            return types != null && types.size() == 1 && !types.contains("null") ? types.iterator().next() : null;
        }
    }

    private static final Set<String> COLLECTION_FACTORIES = Set.of("newHashMap", "newLinkedHashMap", "newHashSet",
            "newLinkedHashSet", "noneOf", "allOf");

    /** A variable's declared type by simple name, or for {@code var} what its initializer makes, or null. */
    private static String declaredType(VariableTree variable) {
        if (!isVar(variable.getType())) return simpleTypeName(variable.getType());
        return switch (variable.getInitializer()) {
            case LiteralTree literal when literal.getKind() == Tree.Kind.INT_LITERAL -> "int";
            case LiteralTree literal when literal.getKind() == Tree.Kind.LONG_LITERAL -> "long";
            case LiteralTree literal when literal.getKind() == Tree.Kind.STRING_LITERAL -> "String";
            case NewClassTree created -> simpleTypeName(created.getIdentifier());
            case NewArrayTree _ -> "[]";
            case MethodInvocationTree call when call.getMethodSelect() instanceof MemberSelectTree select
                    && select.getExpression() instanceof IdentifierTree owner
                    && COLLECTION_FACTORIES.contains(select.getIdentifier().toString()) -> owner.getName().toString();
            case null, default -> null;
        };
    }

    // A lambda parameter written without a type, and a var, both parse with no type tree.
    private static boolean isVar(Tree type) {
        return type == null || type instanceof IdentifierTree id && id.getName().contentEquals("var");
    }

    private static String simpleTypeName(Tree type) {
        return switch (type) {
            case ParameterizedTypeTree parameterized -> simpleTypeName(parameterized.getType());
            case IdentifierTree id -> id.getName().toString();
            case MemberSelectTree select -> select.getIdentifier().toString();
            case AnnotatedTypeTree annotated -> simpleTypeName(annotated.getUnderlyingType());
            case ArrayTypeTree _ -> "[]";
            case PrimitiveTypeTree primitive -> primitive.getPrimitiveTypeKind().toString().toLowerCase();
            case null, default -> null;
        };
    }

    private static boolean isIdentifier(ExpressionTree tree, String name) {
        return tree instanceof IdentifierTree id && id.getName().contentEquals(name);
    }

    private static boolean isStep(UnaryTree unary) {
        return switch (unary.getKind()) {
            case POSTFIX_INCREMENT, PREFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_DECREMENT -> true;
            default -> false;
        };
    }

    private static String methodName(MethodInvocationTree call) {
        return switch (call.getMethodSelect()) {
            case MemberSelectTree select -> select.getIdentifier().toString();
            case IdentifierTree id -> id.getName().toString();
            default -> "";
        };
    }

    /** The identifier a chain of selects and calls starts from, as {@code items} for {@code items.size()}. */
    private static String rootName(ExpressionTree expression) {
        var at = expression;
        while (true) {
            switch (at) {
                case IdentifierTree id -> {
                    return id.getName().toString();
                }
                case MemberSelectTree select -> at = select.getExpression();
                case MethodInvocationTree call -> at = call.getMethodSelect();
                case ParenthesizedTree parenthesized -> at = parenthesized.getExpression();
                case ArrayAccessTree access -> at = access.getExpression();
                case TypeCastTree cast -> at = cast.getExpression();
                case null, default -> {
                    return null;
                }
            }
        }
    }

    /** The identifiers the tree reads or writes, bar the names of the methods it calls, outside nested classes. */
    private static Set<String> identifiers(Tree tree) {
        var names = new HashSet<String>();
        new OutsideClasses() {
            @Override
            public Void visitIdentifier(IdentifierTree id, Void unused) {
                names.add(id.getName().toString());
                return null;
            }

            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                if (!(call.getMethodSelect() instanceof IdentifierTree)) scan(call.getMethodSelect(), null);
                scan(call.getArguments(), null);
                return null;
            }
        }.scan(tree, null);
        return names;
    }

    private static int occurrences(Tree tree, String name) {
        var count = new int[1];
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitIdentifier(IdentifierTree id, Void unused) {
                if (id.getName().contentEquals(name)) count[0]++;
                return null;
            }
        }.scan(tree, null);
        return count[0];
    }

    private static Set<String> assignedNames(Tree tree) {
        var names = new HashSet<String>();
        new OutsideClasses() {
            private void target(ExpressionTree variable) {
                if (variable instanceof IdentifierTree id) names.add(id.getName().toString());
            }

            @Override
            public Void visitAssignment(AssignmentTree assignment, Void unused) {
                target(assignment.getVariable());
                return super.visitAssignment(assignment, unused);
            }

            @Override
            public Void visitCompoundAssignment(CompoundAssignmentTree assignment, Void unused) {
                target(assignment.getVariable());
                return super.visitCompoundAssignment(assignment, unused);
            }

            @Override
            public Void visitUnary(UnaryTree unary, Void unused) {
                if (isStep(unary)) target(unary.getExpression());
                return super.visitUnary(unary, unused);
            }
        }.scan(tree, null);
        return names;
    }

    private static Set<String> declaredIn(Tree tree) {
        var names = new HashSet<String>();
        new OutsideClasses() {
            @Override
            public Void visitVariable(VariableTree variable, Void unused) {
                names.add(variable.getName().toString());
                return super.visitVariable(variable, unused);
            }
        }.scan(tree, null);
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
}
