import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * An image a tool saved is deleted with the conversation (JF-848) or the task run (JF-854) that took it, and a bulk
 * delete never fires an entity hook, so every bulk delete of either first hands what it deletes to
 * {@code ToolImageDeletion}. A site that forgets leaves those images in the workspace for good.
 */
class ToolImageDeletionConformanceTest extends UnitTest {

    @Test
    void everyBulkDeleteOfConversationsFirstHandsTheirIdsToTheToolImageDeletion() throws IOException {
        var scan = scan("DELETE FROM Conversation c", "ToolImageDeletion.deleteAfterCommit(");

        assertEquals(List.of(), scan.offenders(), "these files bulk-delete conversations without first calling "
                + "ToolImageDeletion.deleteAfterCommit with their ids, so the images their turns saved stay");
        assertTrue(scan.sites() >= 2, floorMessage(scan.sites()));
    }

    @Test
    void everyBulkDeleteOfTaskRunsFirstHandsItsPredicateToTheToolImageDeletion() throws IOException {
        var scan = scan("DELETE FROM TaskRun r", "ToolImageDeletion.deleteForTaskRunsAfterCommit(");

        assertEquals(List.of(), scan.offenders(), "these files bulk-delete task runs without first calling "
                + "ToolImageDeletion.deleteForTaskRunsAfterCommit with the same predicate over TaskRun r, so the "
                + "images their turns saved stay");
        assertTrue(scan.sites() >= 6, floorMessage(scan.sites()));
    }

    private record Scan(List<String> offenders, int sites) {}

    /** The files under {@code app/} holding more {@code delete} statements than {@code handOver} calls. */
    private static Scan scan(String delete, String handOver) throws IOException {
        var offenders = new ArrayList<String>();
        int sites = 0;
        try (var files = Files.walk(Path.of(Play.applicationPath.getAbsolutePath()).resolve("app"))) {
            for (var file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                var source = ResourceLeakGateConformanceTest.withoutComments(Files.readString(file));
                int deletes = count(source, delete);
                sites += deletes;
                if (deletes > count(source, handOver)) offenders.add(file.getFileName().toString());
            }
        }
        return new Scan(offenders, sites);
    }

    private static String floorMessage(int sites) {
        return "the scan must still find the delete sites it guards; it found " + sites + ". If a delete site was "
                + "removed, lower the floor to the count found; if the JPQL was respelled, update the statement the "
                + "scan looks for to match it";
    }

    private static int count(String source, String needle) {
        int n = 0;
        for (int at = source.indexOf(needle); at >= 0; at = source.indexOf(needle, at + needle.length())) n++;
        return n;
    }
}
