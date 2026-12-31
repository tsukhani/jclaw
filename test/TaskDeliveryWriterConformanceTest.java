import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** A rule over all of app/: a task's delivery is written only through Task.setDelivery, which records who saved it. */
class TaskDeliveryWriterConformanceTest extends UnitTest {

    @Test
    void noCodeSetsATasksDeliveryWithoutSayingWhoSavesIt() throws IOException {
        var assignment = Pattern.compile("\\.delivery\\s*=(?!=)");
        var offenders = new ArrayList<String>();
        int writers = 0;
        try (var files = Files.walk(Path.of(Play.applicationPath.getAbsolutePath()).resolve("app"))) {
            for (var file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                var source = ResourceLeakGateConformanceTest.withoutComments(Files.readString(file));
                if (assignment.matcher(source).find()) offenders.add(file.getFileName().toString());
                for (int at = source.indexOf(".setDelivery("); at >= 0; at = source.indexOf(".setDelivery(", at + 1)) writers++;
            }
        }

        assertEquals(List.of(), offenders, "these files assign Task.delivery directly, which leaves whoever saved "
                + "the last target as the saver of the new one. Call Task.setDelivery(spec, byOperatorOrMain)");
        assertEquals(2, writers, "the scan must still find the writers it guards: the create and the update that "
                + "the tool and the API share. Update the count when a writer is added or removed");
    }
}
