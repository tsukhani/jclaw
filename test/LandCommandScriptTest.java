import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs {@code jclaw.sh land} in a scratch repository (JF-1580): a main checkout holding this checkout's jclaw.sh and
 * its bin/frontend-inputs.mjs, and a ticket's worktree whose own {@code jclaw.sh} and {@code bin/land-checks.mjs} are
 * stand-ins that record each check they are asked for and fail the one a {@code fail-<check>} or {@code exit-<command>}
 * file names. land runs the branch's own scripts, so the stand-ins are what a branch's real checks would be. git reads no global or system configuration here, so no
 * signing key or hook of this Mac's takes part.
 */
class LandCommandScriptTest extends UnitTest {

    private static final Path REPO = Path.of(Play.applicationPath.getAbsolutePath());
    private static final String BRANCH = "epic/JF-1/task/JF-2";
    private static final String STAND_IN = """
            #!/bin/sh
            echo "$*${JCLAW_TEST_ALSO:+ with $JCLAW_TEST_ALSO}" >> "$LAND_TEST_CALLS"
            if [ -e "fail-$1" ]; then cat "fail-$1"; echo " compile   : FAILED  (0.1s)"; exit 1; fi
            """;

    /** {@code bin/land-checks.mjs}, whose own tests are bin/land-checks.test.mjs: it exits as an {@code exit-<command>} file says. */
    private static final String LAND_CHECKS = """
            import { appendFileSync, existsSync, readFileSync } from "node:fs";
            const [command, ...rest] = process.argv.slice(2);
            appendFileSync(process.env.LAND_TEST_CALLS, `${[command, ...rest].join(" ")}\\n`);
            if (command === "tests") console.log(existsSync("own-tests") ? readFileSync("own-tests", "utf8") : "");
            if (existsSync(`exit-${command}`)) {
              console.log(`${command} says why`);
              process.exit(Number(readFileSync(`exit-${command}`, "utf8")));
            }
            """;
    private static final String UP_TO_CHECK_ARCH = "check --backend-only\nsonar\ntests\ncheck-arch\n";
    private static final String EVERY_CHECK = UP_TO_CHECK_ARCH + "factory\n";

    /** Gradle, for the real {@code check-arch}: each test class it is asked for passes, {@code BTest} aside. */
    private static final String GRADLEW = """
            #!/bin/sh
            echo "gradlew $*" >> "$LAND_TEST_CALLS"
            mkdir -p build/test-results/test
            failures=0
            for class in "$@"; do
              case "$class" in
                BTest) failures=1; echo "BTest > aLimitHolds() FAILED" ;;
                *Test) ;;
                *) continue ;;
              esac
              echo "<testsuite name=\\"$class\\" tests=\\"1\\" failures=\\"$failures\\" errors=\\"0\\">" > "build/test-results/test/TEST-$class.xml"
            done
            exit $failures
            """;

    @TempDir Path tmp;
    private Path main;
    private Path worktree;
    private Path calls;

    private record Run(int exit, String out) {}

    @BeforeEach
    void scratchRepository() throws Exception {
        // git names a worktree by its real path, and macOS's temporary folder sits behind a link.
        var root = tmp.toRealPath();
        main = Files.createDirectory(root.resolve("main"));
        worktree = root.resolve("worktree");
        calls = root.resolve("calls.log");
        Files.writeString(calls, "");
        git(main, "init", "-q", "-b", "main");
        git(main, "config", "user.name", "Land Test");
        git(main, "config", "user.email", "land-test@example.invalid");
        Files.copy(REPO.resolve("jclaw.sh"), main.resolve("jclaw.sh"));
        Files.createDirectories(main.resolve("bin"));
        Files.copy(REPO.resolve("bin/frontend-inputs.mjs"), main.resolve("bin/frontend-inputs.mjs"));
        write(main, "bin/land-checks.mjs", LAND_CHECKS);
        write(main, "app/A.java", "class A {}\n");
        commit(main, "base");
        git(main, "worktree", "add", "-q", "-b", BRANCH, worktree.toString(), "main");
        executable(worktree.resolve("jclaw.sh"), STAND_IN);
        write(worktree, "app/B.java", "class B {}\n");
        commit(worktree, "the ticket's change");
    }

    @Test
    void aBranchWhoseChecksPassLandsAndMainEqualsIt() throws Exception {
        var tip = git(worktree, "rev-parse", "HEAD");

        var run = land(BRANCH);

        assertEquals(0, run.exit(), run.out());
        assertEquals(tip, git(main, "rev-parse", "main"));
        assertEquals(EVERY_CHECK, Files.readString(calls));
        assertEquals("Landed " + BRANCH + ": main is at " + tip + ", after N s.\n"
                + "Once you are done with it: /usr/bin/git worktree remove " + worktree + " && /usr/bin/git branch -d "
                + BRANCH + "\n", lastTwoLines(run.out()).replaceAll("after \\d+ s", "after N s"));
    }

    @Test
    void aLandingStartsTheBuildOfMainOnceMainHasMovedAndStandsWhateverThatSays() throws Exception {
        write(main, "bin/main-build.mjs", """
                import { appendFileSync } from "node:fs";
                import { execFileSync } from "node:child_process";
                const at = execFileSync("/usr/bin/git", ["rev-parse", "main"], { encoding: "utf8" });
                appendFileSync(process.env.LAND_TEST_CALLS, `main-build ${process.argv.slice(2)} ${at}`);
                console.log("Jenkins could not be asked");
                process.exit(2);
                """);
        commit(main, "the script that builds main");
        git(worktree, "rebase", "-q", "main");
        var tip = git(worktree, "rev-parse", "HEAD");

        var run = land(BRANCH);

        assertEquals(0, run.exit(), run.out());
        assertEquals(tip, git(main, "rev-parse", "main"));
        assertEquals(EVERY_CHECK + "main-build landed " + tip + "\n", Files.readString(calls));
        assertEquals("Jenkins could not be asked", run.out().strip().lines().toList().getLast());
    }

    @Test
    void aRefusedLandingStartsNoBuildOfMain() throws Exception {
        write(main, "bin/main-build.mjs", """
                import { appendFileSync } from "node:fs";
                appendFileSync(process.env.LAND_TEST_CALLS, "main-build\\n");
                """);
        commit(main, "the script that builds main");
        git(worktree, "rebase", "-q", "main");
        failOnTheBranch("check-arch");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals(UP_TO_CHECK_ARCH, Files.readString(calls));
    }

    @Test
    void aBranchFailingCheckIsNotLandedAndMainDoesNotMove() throws Exception {
        failOnTheBranch("check");
        var before = git(main, "rev-parse", "main");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals(before, git(main, "rev-parse", "main"));
        assertEquals("check --backend-only\n", Files.readString(calls));
        assertEquals("Not landed: ./jclaw.sh check failed on " + BRANCH + ", and main has not moved. The failing step's "
                + "log:\n  " + worktree.resolve("logs/check-compile.log") + "\n", lastTwoLines(run.out()));
    }

    @Test
    void aBranchFailingCheckArchIsNotLandedAndMainDoesNotMove() throws Exception {
        failOnTheBranch("check-arch");
        var before = git(main, "rev-parse", "main");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals(before, git(main, "rev-parse", "main"));
        assertEquals(UP_TO_CHECK_ARCH, Files.readString(calls));
        assertEquals("Not landed: ./jclaw.sh check-arch failed on " + BRANCH + ", and main has not moved. The failing "
                + "step's log:\n  " + worktree.resolve("logs/test-backend.log") + "\n", lastTwoLines(run.out()));
    }

    @Test
    void theTestsTheBranchChangesRunWithCheckArchOnceNoOtherSuiteRuns() throws Exception {
        write(worktree, "own-tests", "ATest,BTest");
        commit(worktree, "two tests");

        var run = land(BRANCH);

        assertEquals(0, run.exit(), run.out());
        assertEquals("check --backend-only\nsonar\ntests\nwait\ncheck-arch with ATest,BTest\nfactory\n", Files.readString(calls));
    }

    @Test
    void aFailedTestIsNamedInTheRefusal() throws Exception {
        write(worktree, "fail-check-arch", """
                ATest > aLimitHolds() FAILED
                    java.lang.AssertionError at ATest.java:9
                BTest > theNames[2] ab > c FAILED
                > Task :test FAILED
                """);
        commit(worktree, "two failing tests");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertTrue(run.out().endsWith("Not landed: ./jclaw.sh check-arch failed on " + BRANCH + ", and main has not moved. "
                + "The failing step's log:\n  " + worktree.resolve("logs/test-backend.log")
                + "\nIts failed tests:\n  ATest > aLimitHolds()\n  BTest > theNames[2] ab > c\n"), run.out());
    }

    /** The worktree's check-arch is this checkout's here: it has to add the branch's own classes to the rule checks. */
    @Test
    void theBranchsOwnFailingTestRefusesTheLanding() throws Exception {
        Files.copy(REPO.resolve("jclaw.sh"), worktree.resolve("real-jclaw.sh"));
        write(worktree, "jclaw.sh", STAND_IN + """
                if [ "$1" = check-arch ]; then
                  exec env PATH="$PWD/prerequisites:$PATH" JCLAW_PLAYWRIGHT_TEST=0 /bin/bash ./real-jclaw.sh "$@"
                fi
                """);
        executable(worktree.resolve("prerequisites/java"), "#!/bin/sh\necho 'openjdk version \"25\"' >&2\n");
        executable(worktree.resolve("prerequisites/play"), "#!/bin/sh\n");
        Files.copy(REPO.resolve("bin/select-tests.mjs"), worktree.resolve("bin/select-tests.mjs"));
        executable(worktree.resolve("gradlew"), GRADLEW);
        write(worktree, "test/ArchitectureTest.java", "");
        write(worktree, "own-tests", "ATest,BTest");
        commit(worktree, "two tests, one of which fails");
        var before = git(main, "rev-parse", "main");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals(before, git(main, "rev-parse", "main"));
        assertEquals("""
                check --backend-only
                sonar
                tests
                wait
                check-arch with ATest,BTest
                gradlew test --rerun --tests ArchitectureTest --tests ATest --tests BTest
                """, Files.readString(calls));
        assertTrue(run.out().endsWith("Not landed: ./jclaw.sh check-arch failed on " + BRANCH + ", and main has not moved. "
                + "The failing step's log:\n  " + worktree.resolve("logs/test-backend.log")
                + "\nIts failed tests:\n  BTest > aLimitHolds()\n"), run.out());
    }

    @Test
    void aFailedCheckOfTheFactorysOwnStopsTheLandingAndMainDoesNotMove() throws Exception {
        write(worktree, "exit-factory", "1");
        commit(worktree, "a fault in the factory");
        var before = git(main, "rev-parse", "main");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals(before, git(main, "rev-parse", "main"));
        assertEquals(EVERY_CHECK, Files.readString(calls));
        assertEquals("factory says why\nNot landed: the software factory's own checks did not pass on " + BRANCH
                + ", for the reason above, and main has not moved.\n", lastTwoLines(run.out()));
    }

    @Test
    void aTestSuiteThatDoesNotEndStopsTheLandingBeforeTheBranchsTests() throws Exception {
        write(worktree, "own-tests", "ATest");
        write(worktree, "exit-wait", "1");
        commit(worktree, "a test, beside another suite");
        var before = git(main, "rev-parse", "main");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals(before, git(main, "rev-parse", "main"));
        assertEquals("check --backend-only\nsonar\ntests\nwait\n", Files.readString(calls));
        assertEquals("wait says why\nNot landed: another test run on this machine has not ended: land again once it has.\n",
                lastTwoLines(run.out()));
    }

    @Test
    void aSonarIssueStopsTheLandingAndMainDoesNotMove() throws Exception {
        write(worktree, "exit-sonar", "1");
        commit(worktree, "an issue");
        var before = git(main, "rev-parse", "main");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals(before, git(main, "rev-parse", "main"));
        assertEquals("check --backend-only\nsonar\n", Files.readString(calls));
        assertEquals("sonar says why\nNot landed: Sonar's check failed on " + BRANCH + ", for the reason above, and main has "
                + "not moved. Fix each issue it names. For one where Sonar is wrong, land with --sonar-accept <rule>, then "
                + "mark it with /sonar once Jenkins has analysed main.\n", lastTwoLines(run.out()));
    }

    @Test
    void sonarOutOfReachStopsNoLanding() throws Exception {
        write(worktree, "exit-sonar", "3");
        commit(worktree, "Sonar is out of reach");
        var tip = git(worktree, "rev-parse", "HEAD");

        var run = land(BRANCH);

        assertEquals(0, run.exit(), run.out());
        assertEquals(tip, git(main, "rev-parse", "main"));
        assertTrue(run.out().contains("\nsonar says why\n"), run.out());
    }

    @Test
    void anAcceptedSonarRuleIsPassedOnAndAnythingElseIsRefusedBeforeAnyCheck() throws Exception {
        var refused = land(BRANCH, "--sonar-accept", "S2160");

        assertEquals(1, refused.exit(), refused.out());
        assertEquals("Not landed: --sonar-accept takes Sonar's rule keys, such as java:S2160, with commas between them.\n",
                refused.out());
        assertEquals("", Files.readString(calls));

        var run = land(BRANCH, "--sonar-accept", "java:S2160,java:S3400");

        assertEquals(0, run.exit(), run.out());
        assertEquals("check --backend-only\nsonar --accept java:S2160,java:S3400\ntests\ncheck-arch\nfactory\n", Files.readString(calls));
    }

    @Test
    void aBranchThatChangesAFrontendInputRunsTheFrontendChecksToo() throws Exception {
        write(worktree, "frontend/pages/index.vue", "<template><p>x</p></template>\n");
        commit(worktree, "a page");

        var run = land(BRANCH);

        assertEquals(0, run.exit(), run.out());
        assertEquals("check\nsonar\ntests\ncheck-arch\nfactory\n", Files.readString(calls));
    }

    @Test
    void aBranchMainHasMovedPastIsRefusedBeforeAnyCheck() throws Exception {
        write(main, "app/C.java", "class C {}\n");
        commit(main, "another session's landing");
        var before = git(main, "rev-parse", "main");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals("Not landed: main is not an ancestor of " + BRANCH + ": rebase it onto main, rerun the tests it "
                + "touches, and land again.\n", run.out());
        assertEquals("", Files.readString(calls));
        assertEquals(before, git(main, "rev-parse", "main"));
    }

    @Test
    void aWorktreeWithUncommittedChangesIsRefusedBeforeAnyCheck() throws Exception {
        write(worktree, "app/B.java", "class B { int edited; }\n");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals("Not landed: " + worktree + " has uncommitted changes: commit them first.\n M app/B.java\n",
                run.out());
        assertEquals("", Files.readString(calls));
    }

    @Test
    void aBranchWithNoWorktreeOfItsOwnIsRefused() throws Exception {
        git(main, "worktree", "remove", worktree.toString());

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals("Not landed: " + BRANCH + " has no worktree of its own to check it in.\n", run.out());
    }

    @Test
    void aMainCheckoutThatIsNotOnMainIsRefused() throws Exception {
        git(main, "switch", "-q", "-c", "elsewhere");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals("Not landed: the main checkout " + main + " is not on main.\n", run.out());
        assertEquals("", Files.readString(calls));
    }

    @Test
    void uncommittedEditsInTheMainCheckoutThatBlockTheFastForwardAreLeftAsTheyAre() throws Exception {
        write(worktree, "app/A.java", "class A { int landed; }\n");
        commit(worktree, "the ticket edits A");
        write(main, "app/A.java", "class A { int anotherSession; }\n");
        var before = git(main, "rev-parse", "main");

        var run = land(BRANCH);

        assertEquals(1, run.exit(), run.out());
        assertEquals(before, git(main, "rev-parse", "main"));
        assertEquals("class A { int anotherSession; }\n", Files.readString(main.resolve("app/A.java")));
        assertEquals("Not landed: the fast-forward failed, for the reason git gave above. If uncommitted edits in "
                + main + " block it, they are another session's: stop and ask, and never stash, commit "
                + "or discard them.\n", run.out().substring(run.out().lastIndexOf("Not landed:")));
    }

    @Test
    void aBranchAlreadyOnMainHasNothingToLand() throws Exception {
        git(main, "worktree", "add", "-q", "-b", "bug/JF-3", main.resolveSibling("landed").toString(), "main");

        var run = land("bug/JF-3");

        assertEquals(new Run(0, "bug/JF-3 is already on main: nothing to land.\n"), run);
        assertEquals("", Files.readString(calls));
    }

    // --- helpers ---

    private void failOnTheBranch(String check) throws Exception {
        write(worktree, "fail-" + check, "");
        commit(worktree, "fail " + check);
    }

    private static String lastTwoLines(String out) {
        var lines = out.strip().lines().toList();
        return String.join("\n", lines.subList(lines.size() - 2, lines.size())) + "\n";
    }

    private static void write(Path dir, String file, String text) throws Exception {
        Files.createDirectories(dir.resolve(file).getParent());
        Files.writeString(dir.resolve(file), text);
    }

    private static void executable(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private void commit(Path dir, String message) throws Exception {
        git(dir, "add", "-A");
        git(dir, "commit", "-q", "-m", message);
    }

    private Run land(String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("/bin/bash", main.resolve("jclaw.sh").toString(), "land"));
        command.addAll(List.of(arguments));
        return run(main, command);
    }

    private String git(Path dir, String... args) throws Exception {
        var command = new ArrayList<>(List.of("/usr/bin/git", "-C", dir.toString()));
        command.addAll(List.of(args));
        var run = run(dir, command);
        assertEquals(0, run.exit(), String.join(" ", command) + ": " + run.out());
        return run.out().strip();
    }

    private Run run(Path dir, List<String> command) throws Exception {
        var pb = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        var env = pb.environment();
        // A landing of this class's own branch runs it with JCLAW_TEST_ALSO set.
        env.keySet().removeIf(variable -> variable.startsWith("GIT_") || variable.startsWith("JCLAW_"));
        env.put("GIT_CONFIG_GLOBAL", "/dev/null");
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("LAND_TEST_CALLS", calls.toString());
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(Duration.ofSeconds(60)), String.join(" ", command) + " hung");
        return new Run(p.exitValue(), out);
    }
}
