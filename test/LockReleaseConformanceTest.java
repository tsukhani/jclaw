import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.CatchTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.TryTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A lock left held blocks each later caller for good, and no other check reports one: Sonar removed its rule (S2222) in
 * 26.11, and that rule missed the plain cases below (JF-1633). So the statement after each {@code lock()} or
 * {@code lockInterruptibly()} in {@code app/} is a {@code try} whose {@code finally} always unlocks the same lock, or the
 * method is in {@link #RELEASED_ANOTHER_WAY}. A {@code tryLock()} is not read: what follows depends on its answer.
 */
class LockReleaseConformanceTest extends UnitTest {

    private static final Path ROOT = Path.of(Play.applicationPath.getAbsolutePath());
    private static final Set<String> TAKES = Set.of("lock", "lockInterruptibly");

    /** A new entry needs the operator's yes, as a suppression of a check does. */
    private static final Map<String, String> RELEASED_ANOTHER_WAY = Map.of(
            "app/services/ConversationTurnStream.java lockChannel", "returns the channel locked, for its caller to unlock",
            "app/services/SubscriptionValue.java held", "taken in the if before the try that unlocks it",
            "app/tools/FsLocks.java runUnderFileLocks", "takes several inside the try, which unlocks those it took",
            "app/tools/PlaywrightBrowserTool.java acquireHolder", "returns the holder locked, for its caller to unlock");

    @Test
    void everyLockTakenInAppIsReleasedInAFinally() throws IOException {
        var sources = new ArrayList<JavaFileObject>();
        try (var tree = Files.walk(ROOT.resolve("app"))) {
            for (var file : tree.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                var text = Files.readString(file);
                if (TAKES.stream().anyMatch(take -> text.contains("." + take + "()"))) {
                    sources.add(source(ROOT.relativize(file).toString(), text));
                }
            }
        }
        var found = unreleased(sources);
        var unlisted = found.entrySet().stream().filter(e -> !RELEASED_ANOTHER_WAY.containsKey(e.getKey()))
                .map(e -> e.getKey() + ": " + e.getValue()).toList();
        assertEquals(List.of(), unlisted, "these locks can stay held: make the statement after the lock() a try whose "
                + "finally unlocks it");
        assertEquals(new TreeSet<>(RELEASED_ANOTHER_WAY.keySet()), found.keySet(),
                "a method in RELEASED_ANOTHER_WAY takes no lock that way any more: delete its entry");
    }

    @Test
    void onlyATryThatAlwaysUnlocksTheSameLockCounts() throws IOException {
        assertEquals(new TreeMap<>(Map.of(
                "x.java noTry", List.of("line 13 a.lock()"),
                "x.java unlockedOnOnePath", List.of("line 18 a.lock()"),
                "x.java neverUnlocked", List.of("line 23 a.lock()"),
                "x.java unlockedOnlySometimes", List.of("line 26 a.lock()"),
                "x.java anotherLockUnlocked", List.of("line 30 a.lockInterruptibly()"),
                "x.java unlockedOnlyOnFailure", List.of("line 34 a.lock()"),
                "x.java asAnIfsOnlyStatement", List.of("line 38 a.lock()"),
                "x.java asALambda", List.of("line 41 a.lock()"),
                "x.java unlockedOnlyWhenCleanupFails", List.of("line 43 a.lock()"))),
                unreleased(List.of(source("x.java", """
                        class Probe {
                            void released() {
                                a.lock();
                                try { work(); } finally { a.unlock(); }
                            }
                            void releasedAfterAnotherCleanup() {
                                this.a.lockInterruptibly();
                                // a comment is no statement
                                try { work(); } finally { try { clean(); } finally { this.a.unlock(); } }
                            }
                            void notALock() { var held = own.lock(); }
                            void noTry() {
                                a.lock();
                                work();
                                a.unlock();
                            }
                            void unlockedOnOnePath(boolean ok) {
                                a.lock();
                                if (ok) return;
                                a.unlock();
                            }
                            void neverUnlocked() {
                                a.lock();
                            }
                            void unlockedOnlySometimes(boolean ok) {
                                a.lock();
                                try { work(); } finally { if (ok) a.unlock(); }
                            }
                            void anotherLockUnlocked() {
                                a.lockInterruptibly();
                                try { work(); } finally { b.unlock(); }
                            }
                            void unlockedOnlyOnFailure() {
                                a.lock();
                                try { work(); } catch (RuntimeException e) { a.unlock(); }
                            }
                            void asAnIfsOnlyStatement(boolean ok) {
                                if (ok) a.lock();
                                try { work(); } finally { a.unlock(); }
                            }
                            void asALambda() { run(() -> a.lock()); }
                            void unlockedOnlyWhenCleanupFails() {
                                a.lock();
                                try { work(); } finally { try { clean(); } catch (RuntimeException e) { a.unlock(); } }
                            }
                        }
                        """))));
    }

    /** Each method that takes a lock it does not go on to release in a finally, with where it takes it. */
    private static TreeMap<String, List<String>> unreleased(List<JavaFileObject> sources) throws IOException {
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var task = (JavacTask) ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, diagnostics, List.of("-proc:none"), null, sources);
        var found = new TreeMap<String, List<String>>();
        var positions = Trees.instance(task).getSourcePositions();
        for (var unit : task.parse()) scan(unit, positions, found);
        assertEquals(List.of(), diagnostics.getDiagnostics().stream()
                .filter(d -> d.getKind() == Diagnostic.Kind.ERROR).toList(), "a source that does not parse may hide a lock");
        return found;
    }

    private static void scan(CompilationUnitTree unit, SourcePositions positions, Map<String, List<String>> found) {
        new TreePathScanner<@Nullable Void, @Nullable Void>() {
            @Override
            public @Nullable Void visitMethodInvocation(MethodInvocationTree call, @Nullable Void unused) {
                var statement = getCurrentPath().getParentPath();
                // A call whose value is used is no Lock's, whose lock() returns nothing.
                if (call.getMethodSelect() instanceof MemberSelectTree select && call.getArguments().isEmpty()
                        && TAKES.contains(select.getIdentifier().toString())
                        && (statement.getLeaf() instanceof ExpressionStatementTree
                                || statement.getLeaf() instanceof LambdaExpressionTree)
                        && !(after(statement) instanceof TryTree next && unlocks(next, select.getExpression() + ".unlock()"))) {
                    var line = unit.getLineMap().getLineNumber(positions.getStartPosition(unit, call));
                    found.computeIfAbsent(unit.getSourceFile().getName().substring(1) + " " + method(statement),
                            _ -> new ArrayList<>()).add("line " + line + " " + call);
                }
                return super.visitMethodInvocation(call, unused);
            }
        }.scan(unit, null);
    }

    /** The statement after {@code statement} in its block, or null where it is the last or in none. */
    private static @Nullable StatementTree after(TreePath statement) {
        List<? extends StatementTree> block = switch (statement.getParentPath().getLeaf()) {
            case BlockTree b -> b.getStatements();
            case CaseTree c when c.getStatements() != null -> c.getStatements();
            default -> List.of();
        };
        var next = block.indexOf(statement.getLeaf()) + 1;
        return next > 0 && next < block.size() ? block.get(next) : null;
    }

    private static boolean unlocks(TryTree next, String unlock) {
        return Boolean.TRUE.equals(new TreeScanner<@Nullable Boolean, @Nullable Void>() {
            @Override
            public @Nullable Boolean visitMethodInvocation(MethodInvocationTree call, @Nullable Void unused) {
                return call.toString().equals(unlock) ? Boolean.TRUE : super.visitMethodInvocation(call, unused);
            }

            @Override
            public @Nullable Boolean visitIf(IfTree sometimes, @Nullable Void unused) {
                return null;
            }

            @Override
            public @Nullable Boolean visitCatch(CatchTree onFailure, @Nullable Void unused) {
                return null;
            }

            @Override
            public @Nullable Boolean visitLambdaExpression(LambdaExpressionTree later, @Nullable Void unused) {
                return null;
            }

            @Override
            public @Nullable Boolean reduce(@Nullable Boolean one, @Nullable Boolean other) {
                return Boolean.TRUE.equals(one) || Boolean.TRUE.equals(other);
            }
        }.scan(next.getFinallyBlock(), null));
    }

    private static String method(TreePath at) {
        for (var path = at; path != null; path = path.getParentPath()) {
            if (path.getLeaf() instanceof MethodTree method) return method.getName().toString();
        }
        return "<initializer>";
    }

    private static JavaFileObject source(String path, String text) {
        return new SimpleJavaFileObject(URI.create("string:///" + path), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return text;
            }
        };
    }
}
