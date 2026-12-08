import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * JF-848: an image a tool saved is deleted with the conversation that took it, and a bulk delete never fires an entity
 * hook, so every bulk delete of conversations hands their ids to {@code ToolImageDeletion.deleteAfterCommit} first. A
 * site that forgets leaves those images in the workspace for good.
 */
class ToolImageDeletionConformanceTest extends UnitTest {

    private static final String BULK_DELETE = "DELETE FROM Conversation c";
    private static final String HAND_OVER = "ToolImageDeletion.deleteAfterCommit(";

    @Test
    void everyBulkDeleteOfConversationsFirstHandsTheirIdsToTheToolImageDeletion() throws IOException {
        var offenders = new ArrayList<String>();
        int sites = 0;
        try (var files = Files.walk(Path.of(Play.applicationPath.getAbsolutePath()).resolve("app"))) {
            for (var file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                var source = ResourceLeakGateConformanceTest.withoutComments(Files.readString(file));
                int deletes = count(source, BULK_DELETE);
                sites += deletes;
                if (deletes > count(source, HAND_OVER)) offenders.add(file.getFileName().toString());
            }
        }
        assertEquals(List.of(), offenders, "these files bulk-delete conversations without first calling "
                + "ToolImageDeletion.deleteAfterCommit with their ids, so the images their turns saved stay");
        assertTrue(sites >= 2, "the scan must still find the delete sites it guards; it found " + sites
                + ". If a delete site was removed, lower the floor to the count found; if the JPQL was respelled, "
                + "update BULK_DELETE to match it");
    }

    private static int count(String source, String needle) {
        int n = 0;
        for (int at = source.indexOf(needle); at >= 0; at = source.indexOf(needle, at + needle.length())) n++;
        return n;
    }
}
