import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.CatchTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.TryTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreeScanner;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A lock left held blocks each later caller for good, and no other check reports one: Sonar removed its rule (S2222) in
 * 26.11, and that rule missed the plain cases below (JF-1633). So the statement after each {@code lock()} or
 * {@code lockInterruptibly()} in {@code app/} is a {@code try} whose {@code finally} always unlocks the same lock, or the
 * lock is in {@link #RELEASED_ANOTHER_WAY}. A {@code tryLock()} is not read: what follows depends on its answer.
 */
class LockReleaseConformanceTest extends UnitTest {

    private static final Set<String> TAKES = Set.of("lock", "lockInterruptibly");

    /** A new entry needs the operator's yes, as a suppression of a check does. */
    private static final Map<String, String> RELEASED_ANOTHER_WAY = Map.of(
            "app/services/ConversationTurnStream.java lockChannel channel.lock.lock()",
            "returns the channel locked, for its caller to unlock",
            "app/services/SubscriptionValue.java held REBUILD.lock()", "taken in the if before the try that unlocks it",
            "app/tools/FsLocks.java runUnderFileLocks locks.get(acquired).lock()",
            "takes several inside the try, which unlocks those it took",
            "app/tools/PlaywrightBrowserTool.java acquireHolder holder.lock.lock()",
            "returns the holder locked, for its caller to unlock");

    @Test
    void everyLockTakenInAppIsReleasedInAFinally() throws IOException {
        var found = JavaSources.faults(JavaSources.app(text -> TAKES.stream()
                .anyMatch(take -> text.contains("." + take + "()"))), LockReleaseConformanceTest::unreleased);

        assertEquals(List.of(), found.entrySet().stream().filter(e -> !RELEASED_ANOTHER_WAY.containsKey(e.getKey()))
                .map(e -> e.getKey() + " at line " + e.getValue()).toList(), "these locks can stay held: make the statement "
                + "after the lock() a try whose finally unlocks it");
        assertEquals(new TreeSet<>(RELEASED_ANOTHER_WAY.keySet()), found.keySet(),
                "an entry of RELEASED_ANOTHER_WAY names no lock its method takes that way any more: delete it");
    }

    @Test
    void onlyATryThatAlwaysUnlocksTheSameLockCounts() throws IOException {
        assertEquals(new TreeMap<>(Map.of(
                "x.java noTry a.lock()", List.of(13L),
                "x.java unlockedOnOnePath a.lock()", List.of(18L),
                "x.java neverUnlocked a.lock()", List.of(23L),
                "x.java unlockedOnlySometimes a.lock()", List.of(26L),
                "x.java anotherLockUnlocked a.lockInterruptibly()", List.of(30L),
                "x.java unlockedOnlyOnFailure a.lock()", List.of(34L),
                "x.java asAnIfsOnlyStatement a.lock()", List.of(38L),
                "x.java asALambda a.lock()", List.of(41L),
                "x.java unlockedOnlyWhenCleanupFails a.lock()", List.of(43L))),
                JavaSources.faults(List.of(JavaSources.of("x.java", """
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
                        """)), LockReleaseConformanceTest::unreleased));
    }

    /** The lock taken at {@code at} and not released in a finally, or null. */
    private static @Nullable String unreleased(TreePath at) {
        if (!(at.getLeaf() instanceof MethodInvocationTree call && call.getArguments().isEmpty()
                && call.getMethodSelect() instanceof MemberSelectTree select
                && TAKES.contains(select.getIdentifier().toString()))) return null;
        var statement = at.getParentPath();
        // A call whose value is used is no Lock's, whose lock() returns nothing.
        if (!(statement.getLeaf() instanceof ExpressionStatementTree || statement.getLeaf() instanceof LambdaExpressionTree)) {
            return null;
        }
        var released = after(statement) instanceof TryTree next && unlocks(next, select.getExpression() + ".unlock()");
        return released ? null : call.toString();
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
}
