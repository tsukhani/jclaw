import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * A red backend suite's build archives which test JVM ran each class, then wipes its workspace (JF-767). The archive step
 * runs on such a build alone and passes on a missing file, so nothing else would say that it archives none.
 */
class ClassPlacementConformanceTest extends UnitTest {

    private static final Pattern WRITTEN = Pattern.compile("tasks\\.named<Test>\\(\"test\"\\) \\{[^}]*"
            + "addTestListener\\(ClassPlacement\\(layout\\.projectDirectory\\.file\\(\"([^\"]+)\"\\)\\.asFile\\)\\)");
    private static final Pattern ARCHIVED_ON_FAILURE =
            Pattern.compile("failure \\{[^}]*archiveArtifacts artifacts: '([^']+)'");

    @Test
    void aRedBackendSuitesBuildArchivesTheFileTheTestTaskListsItsClassesIn() throws IOException {
        var written = WRITTEN.matcher(uncommented("build.gradle.kts"));
        assertTrue(written.find(), "build.gradle.kts's test task no longer lists the JVM each class ran in: restore "
                + "addTestListener(ClassPlacement(layout.projectDirectory.file(\"<path>\").asFile)) in it, or update "
                + "this test with it");
        var archived = ARCHIVED_ON_FAILURE.matcher(backendTestStage());
        assertTrue(archived.find(), "the Jenkinsfile's Test > Backend stage archives nothing when the suite fails: "
                + "restore archiveArtifacts artifacts: '" + written.group(1) + "' in its post { failure } block");
        assertEquals(written.group(1), archived.group(1), "the Jenkinsfile archives another file than the one "
                + "build.gradle.kts's test task writes: give both the same path");
    }

    private static String backendTestStage() throws IOException {
        var jenkinsfile = uncommented("Jenkinsfile");
        int test = jenkinsfile.indexOf("stage('Test')");
        int backend = jenkinsfile.indexOf("stage('Backend')", test);
        int frontend = jenkinsfile.indexOf("stage('Frontend')", backend);
        assertTrue(test >= 0 && backend > test && frontend > backend,
                "the Jenkinsfile's Test stage no longer holds Backend ahead of Frontend: update this test with it");
        return jenkinsfile.substring(backend, frontend);
    }

    /** Whole-line comments only: the Jenkinsfile's globs hold the two characters that open a block comment. */
    private static String uncommented(String file) throws IOException {
        return Files.readString(Path.of(Play.applicationPath.getAbsolutePath()).resolve(file))
                .replaceAll("(?m)^\\s*//.*$", "");
    }
}
