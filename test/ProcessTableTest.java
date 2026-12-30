import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import utils.ProcessTable;
import utils.ProcessTable.Row;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

class ProcessTableTest extends UnitTest {

    @TempDir
    private Path proc;

    @BeforeEach
    void whatElseProcHolds() throws Exception {
        Files.createDirectory(proc.resolve("sys"));
        Files.writeString(proc.resolve("uptime"), "1 1");
    }

    @Test
    void readsEachProcessWithItsParentAndStart() throws Exception {
        listed(1, "init", 0, 5);
        listed(42, "node", 1, 900);
        assertEquals(List.of(new Row(1, 0, 5), new Row(42, 1, 900)), rows());
    }

    @Test
    void aNameWithSpacesAndParenthesesDoesNotShiftTheFields() throws Exception {
        listed(7, "a) S 99 (b c)", 3, 11);
        assertEquals(List.of(new Row(7, 3, 11)), rows());
    }

    @Test
    void aProcessThatEndsWhileItIsReadIsLeftOut() throws Exception {
        Files.createDirectory(proc.resolve("8"));
        listed(9, "sh", 1, 12);
        assertEquals(List.of(new Row(9, 1, 12)), rows());
    }

    @Test
    void aProcThatCannotBeReadListsNothing() {
        assertEquals(List.of(), ProcessTable.rows(proc.resolve("absent")));
    }

    @Test
    void listsAllBelowARootAndNothingBesideIt() {
        var child = new Row(20, 10, 2);
        var grandchild = new Row(15, 20, 3);
        var sibling = new Row(11, 1, 1);
        assertEquals(List.of(child, grandchild), ProcessTable.below(List.of(new Row(10, 1, 1), sibling, grandchild, child), 10));
        assertEquals(List.of(), ProcessTable.below(List.of(child, grandchild, sibling), 15));
    }

    /** A pid that ends and is used again during the read can make two rows each other's parent. */
    @Test
    void rowsThatNameEachOtherAsParentAreListedOnce() {
        var one = new Row(20, 21, 2);
        var other = new Row(21, 20, 3);
        assertEquals(List.of(other, one), ProcessTable.below(List.of(one, other), 20));
    }

    @Test
    void theDescendantsOfARunningProgramAreThoseJavaLists() throws Exception {
        var program = new ProcessBuilder("/bin/sh", "-c", "(sleep 4795 & sleep 4795 & wait) & sleep 4795 & echo ready; wait").start();
        try {
            assertEquals("ready", program.inputReader().readLine());
            var root = program.toHandle();
            AwaitFixture.await().untilAsserted(() -> assertEquals(4, root.descendants().count()));
            assertEquals(Set.copyOf(root.descendants().toList()), Set.copyOf(ProcessTable.descendants(root)));
            assertTrue(ProcessTable.all().containsAll(root.descendants().toList()));
            assertTrue(ProcessTable.all().contains(ProcessHandle.current()));
        } finally {
            var started = program.descendants().toList();
            program.destroyForcibly();
            started.forEach(ProcessHandle::destroyForcibly);
        }
    }

    private List<Row> rows() {
        return ProcessTable.rows(proc).stream().sorted(Comparator.comparingLong(Row::pid)).toList();
    }

    /** Writes a {@code stat} as Linux does: the start time is its 22nd field, with more after it. */
    private void listed(long pid, String name, long parent, long started) throws Exception {
        var process = Files.createDirectory(proc.resolve(String.valueOf(pid)));
        Files.writeString(process.resolve("stat"),
                "%d (%s) S %d 5 5 0 -1 4194560 1 0 0 0 1 2 0 0 20 0 1 0 %d 8192 100 18446744073709551615".formatted(pid, name, parent, started) + "\n");
    }
}
