import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.Play;
import play.test.UnitTest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pins how long jclaw.sh lets a start take to answer: 120 s, and 240 s for the first start after an upgrade, which
 * then rolls back (JF-977). {@code do_upgrade} and {@code wait_for_backend_ready} run as written against a scratch
 * install, on a clock that only the stubbed {@code sleep} moves; the server's answers are stubbed too.
 */
class UpgradeStartBudgetScriptTest extends UnitTest {

    private static final int NEVER = Integer.MAX_VALUE;

    private static final List<String> START_FUNCTIONS = List.of("wait_for_backend_ready", "print_startup_error_block",
            "system_out_size", "system_out_since", "explain_database_damage", "upgrade_start_pending", "upgrade_start_answered", "upgrade_current_version");
    private static final List<String> UPGRADE_FUNCTIONS = List.of("do_upgrade", "upgrade_unavailable_reason",
            "is_developer_clone", "upgrade_install_kind", "upgrade_asset_name", "upgrade_current_version", "version_gt",
            "upgrade_status", "upgrade_remote_size", "upgrade_download", "extract_zip", "sha256_file", "upgrade_swap_in",
            "stays_in_place", "jre_javas_in", "keeps_jre_beside",
            "jre_for_older_release", "jre_after_older_release", "move_entries", "merge_absent", "_merge_absent", "release_path_is_yours", "listed_sha", "listed_under",
            "upgrade_unswap", "upgrade_rollback", "upgrade_abort", "upgrade_cleanup", "upgrade_health_ok", "upgrade_probe");
    private static final List<String> START_SETTINGS = List.of("UPGRADE_START_BUDGET");
    private static final List<String> UPGRADE_SETTINGS = List.of("UPGRADE_START_BUDGET", "UPGRADE_FROM", "UPGRADE_TO",
            "UPGRADE_STARTED", "UPGRADE_CHECK", "UPGRADE_SWAPPED", "UPGRADE_PREV", "UPGRADE_DB_BACKUP", "UPGRADE_STAGING",
            "UPGRADE_DIR", "UPGRADE_STAYS", "UPGRADE_REPO", "UPGRADE_API", "UPGRADE_DL", "UPGRADE_LAST_UNSIGNED", "UPGRADE_NO_MERGE", "RELEASE_FILES",
            "MERGE_SHIPPED", "MERGE_KEPT", "MERGE_LEFT");

    /** Unset, SECONDS is a plain variable: only sleep moves it, so the limit is met to the second on any host. */
    private static final String CLOCK = """
            unset SECONDS
            SECONDS=0
            sleep() { if [[ "$1" == 0.2 ]]; then SECONDS=$((SECONDS + 1)); else SECONDS=$((SECONDS + $1)); fi; }
            """;

    /** The new release's start: the wait itself, for a server that answers ANSWERS_AT seconds in. */
    private static final String START = """
            curl() { (( SECONDS >= ANSWERS_AT )); }
            kill_tree() { echo killed >> "$CALLS"; }
            case "$1" in
                start)
                    echo $$ > "$SCRIPT_DIR/server.pid"
                    ls -A "$SCRIPT_DIR/.jclaw-upgrade" > "$HELD" 2>/dev/null || true
                    rc=0
                    wait_for_backend_ready || rc=1
                    echo "$SECONDS" > "$WAITED"
                    [[ "$rc" == 1 ]] || touch "$ANSWERING"
                    exit "$rc" ;;
                stop) rm -f "$ANSWERING" ;;
            esac
            """;

    /**
     * The HTTP clients against a release that takes each probe's connection and answers none until ANSWERS_AT seconds in.
     * Each runs as long as the real one would given its arguments: curl sets no limit of its own, and GNU wget waits
     * 900 s for a reply and tries 20 times.
     */
    private static final String HANGING_CLIENTS = """
            hangs_for() { SECONDS=$((SECONDS + $1)); (( SECONDS >= ANSWERS_AT )); }
            curl() {
                local limit=86400
                while (($#)); do
                    if [[ "$1" == --max-time ]]; then limit=$2; fi
                    shift
                done
                hangs_for "$limit"
            }
            wget() {
                local tries=20 timeout=900 arg
                for arg in "$@"; do
                    case "$arg" in
                        --tries=*) tries=${arg#*=} ;;
                        --timeout=*) timeout=${arg#*=} ;;
                    esac
                done
                hangs_for $((tries * timeout))
            }
            """;

    /** Leaves wget as the one client: nothing else the check runs comes from PATH. */
    private static final String NO_CURL = """
            unset -f curl
            PATH=/nonexistent
            """;

    private static final String UPGRADE = """
            curl() {
                case "$*" in
                    */api/status*) [[ -f "$ANSWERING" ]] ;;
                    *) command curl "$@" ;;
                esac
            }
            is_container() { return 1; }
            shim_is_free() { return 1; }
            do_stop_prod() { :; }
            BACKEND_PORT=9000
            ASSUME_YES=1
            UPGRADE_VERSION=v1.0.2
            """;

    @TempDir Path tmp;

    private Path home;
    /** What the new release's jclaw.sh defines besides what its start needs. */
    private String releaseFunctions = "";

    @BeforeEach
    void anInstall() throws Exception {
        home = Files.createDirectories(tmp.resolve("jclaw"));
        write("conf/application.conf", "application.version=1.0.1\n");
        write("data/jclaw.mv.db", "the database");
        write("jclaw.sh", "#!/bin/bash\necho \"old release: $1\" >> \"$CALLS\"\n");
        Files.createDirectories(home.resolve("logs"));
    }

    @Test
    void anUpgradeKeepsAReleaseThatAnswersJustInsideFourMinutes() throws Exception {
        var run = upgradeToAReleaseAnsweringAfter(239);

        assertEquals(0, run.exit(), run.out());
        assertEquals("239", waited());
        assertEquals("done", status().get("phase").getAsString());
        assertEquals("Upgraded to 1.0.2.", status().get("message").getAsString());
        assertEquals("application.version=1.0.2\n", Files.readString(home.resolve("conf/application.conf")));
        assertEquals(List.of(), calls());
    }

    @Test
    void anUpgradeRollsBackAReleaseThatDoesNotAnswerInFourMinutes() throws Exception {
        var run = upgradeToAReleaseAnsweringAfter(240);

        assertEquals(1, run.exit(), run.out());
        assertEquals("240", waited());
        assertTrue(run.out().lines().toList().contains("Error: backend did not answer on port 9000 within 240 seconds."), run.out());
        assertEquals("rolled-back", status().get("phase").getAsString());
        assertEquals("Upgrade to 1.0.2 failed; rolled back to 1.0.1.", status().get("message").getAsString());
        assertEquals("application.version=1.0.1\n", Files.readString(home.resolve("conf/application.conf")));
        assertEquals(List.of("killed", "old release: start"), calls());
    }

    /** For each way one rolls back: no answer, a step that fails, a stop nothing foresaw. Only the Upgrade page makes logs/upgrade.log. */
    @ParameterizedTest
    @ValueSource(strings = {"",
            "cp() { [[ \"$1\" != */conf/application.conf ]] && command cp \"$@\"; }\n",
            "shim_is_free() { exit 1; }\n"})
    void anUpgradeThatRollsBackNamesTheOutputAboveAndNoLogFile(String failingStep) throws Exception {
        var run = upgradeToAReleaseAnsweringAfter(240, failingStep);

        assertEquals(1, run.exit(), run.out());
        assertEquals("Rolled back to 1.0.1. The output above shows what failed.", run.out().lines().toList().getLast(), run.out());
        assertFalse(run.out().contains("upgrade.log"), run.out());
        assertEquals("application.version=1.0.1\n", Files.readString(home.resolve("conf/application.conf")));
        assertEquals("old release: start", calls().getLast());
    }

    /** Agents' commands find the install read-only, and may write what is beside it. */
    @Test
    void anUpgradeKeepsTheOldReleaseInsideTheInstallUntilTheNewOneAnswers() throws Exception {
        assertNothingIsKeptBesideTheInstall(upgradeToAReleaseAnsweringAfter(239), 0);
    }

    @Test
    void anUpgradeThatRollsBackTakesTheOldReleaseFromInsideTheInstall() throws Exception {
        assertNothingIsKeptBesideTheInstall(upgradeToAReleaseAnsweringAfter(240), 1);
    }

    private void assertNothingIsKeptBesideTheInstall(Run upgrade, int exit) throws Exception {
        assertEquals(exit, upgrade.exit(), upgrade.out());
        assertEquals(List.of("previous", "release.N"), held());
        assertFalse(Files.exists(home.resolve(".jclaw-upgrade")));
        try (var folders = Files.list(tmp)) {
            assertEquals(List.of(home), folders.filter(Files::isDirectory).toList());
        }
    }

    /** {@code upgrade --version} to a release up to v1.1.22, which looks for its Java beside the install and patches it there. */
    @Test
    void anUpgradeToAnEarlierReleaseLeavesJClawsJavaWhereThatReleaseKeepsIt() throws Exception {
        javaInside();
        Files.writeString(Files.createDirectories(tmp.resolve("jre")).resolve("notes.txt"), "a project of the operator's\n");

        var run = upgradeToAReleaseAnsweringAfter(239);

        assertEquals(0, run.exit(), run.out());
        assertEquals("the java\n", Files.readString(tmp.resolve("jre/zulu/bin/java")));
        assertEquals(List.of("conf", "data", "jclaw.sh", "logs"), listing(home).stream().filter(name -> !name.equals("server.pid")
                && !name.equals(".jclaw-manifest")).toList(), "a later upgrade's first start would take the Java left here for the newer one");
        assertEquals(List.of("backups", "jclaw.mv.db"), listing(home.resolve("data")));
        var aside = listing(tmp).stream().filter(name -> name.startsWith("jre.")).toList();
        assertEquals(1, aside.size(), aside.toString());
        assertEquals("a project of the operator's\n", Files.readString(tmp.resolve(aside.getFirst()).resolve("notes.txt")));
    }

    @Test
    void anUpgradeToAnEarlierReleaseThatRollsBackLeavesJClawsJavaInTheInstall() throws Exception {
        javaInside();

        var run = upgradeToAReleaseAnsweringAfter(240);

        assertEquals(1, run.exit(), run.out());
        assertEquals("the java\n", Files.readString(home.resolve("jre/zulu/bin/java")));
        assertEquals("inside\n", Files.readString(home.resolve(".jclaw-java")));
        assertTrue(Files.exists(home.resolve("jre.previous/zulu/bin/java")));
        assertTrue(Files.exists(home.resolve("data/jre.staged/manifest")));
    }

    @Test
    void anUpgradeToAReleaseThatKeepsItsJavaInsidePutsNoneBesideTheInstall() throws Exception {
        javaInside();
        releaseFunctions = "jre_parent() {\n    :\n}\n";

        var run = upgradeToAReleaseAnsweringAfter(239);

        assertEquals(0, run.exit(), run.out());
        assertEquals("the java\n", Files.readString(home.resolve("jre/zulu/bin/java")));
        assertEquals("inside\n", Files.readString(home.resolve(".jclaw-java")));
        assertTrue(Files.exists(home.resolve("data/jre.staged/manifest")));
        assertEquals(List.of(), listing(tmp).stream().filter(name -> name.startsWith("jre")).toList());
    }

    private void javaInside() throws Exception {
        for (var folder : List.of("jre", "jre.previous")) write(folder + "/zulu/bin/java", "the java\n");
        write(".jclaw-java", "inside\n");
        write("data/jre.staged/manifest", "version=25.0.9\n");
    }

    /** An upgrade killed between its swap and its merge leaves the only copy of what the operator added. */
    @Test
    void anUpgradeKeepsWhatAnEarlierOneThatWasCutShortHadMovedAside() throws Exception {
        write(".jclaw-upgrade/previous/skills/my-own/SKILL.md", "a skill the operator wrote");

        var run = upgradeToAReleaseAnsweringAfter(239);

        assertEquals(0, run.exit(), run.out());
        var kept = listing(home.resolve(".jclaw-upgrade"));
        assertEquals(1, kept.size(), kept.toString());
        assertEquals("a skill the operator wrote",
                Files.readString(home.resolve(".jclaw-upgrade").resolve(kept.getFirst()).resolve("skills/my-own/SKILL.md")));
        assertTrue(run.out().contains("""
                    An earlier upgrade was cut short. What it had moved aside is now in %s/.jclaw-upgrade/%s.
                    Delete that folder once you have checked that nothing of yours is missing.
                """.formatted(home, kept.getFirst())), run.out());
    }

    private static List<String> listing(Path folder) throws Exception {
        try (var files = Files.list(folder)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    /** What the upgrade's folder held when the new release started. */
    private List<String> held() throws Exception {
        return Files.readString(tmp.resolve("held")).replaceAll("release\\.\\d+", "release.N").lines().sorted().toList();
    }

    @Test
    void anOrdinaryStartHasTwoMinutesToAnswer() throws Exception {
        var inTime = start(119);
        assertEquals(0, inTime.exit(), inTime.out());
        assertEquals("119", waited());

        var late = start(120);
        assertEquals(1, late.exit(), late.out());
        assertEquals("120", waited());
        assertTrue(late.out().lines().toList().contains("Error: backend did not answer on port 9000 within 120 seconds."), late.out());
    }

    @Test
    void aStartThatHangsOnADamagedDatabaseNamesTheRepair() throws Exception {
        var healthy = start(NEVER);
        assertFalse(healthy.out().contains("repair"), healthy.out());

        write("logs/system.out", "Caused by: org.h2.mvstore.MVStoreException: File corrupted in chunk 570, expected page length 4..3072, got 0 [2.6.260/6]\n");
        var hung = start(NEVER);
        assertEquals(1, hung.exit(), hung.out());
        assertEquals(List.of("       The database file is damaged. To get JClaw running again:", "         ./jclaw.sh repair"),
                hung.out().lines().dropWhile(line -> !line.startsWith("Error: backend did not answer")).skip(1).limit(2).toList(), hung.out());
    }

    @Test
    void theStartThatFollowsARollbackOrAFinishedOrInterruptedUpgradeHasTwoMinutes() throws Exception {
        for (var phase : List.of("rolling-back", "done", "swapping")) {
            upgradeLeft(phase, "1.0.1");
            assertEquals(1, start(NEVER).exit(), phase);
            assertEquals("120", waited(), phase);
            assertEquals(phase, status().get("phase").getAsString());
        }
    }

    @Test
    void aFileNamingAReleaseThatIsNotTheInstalledOneLeavesTheStartTwoMinutes() throws Exception {
        upgradeLeft("starting", "1.0.2");

        assertEquals(1, start(NEVER).exit());
        assertEquals("120", waited());
    }

    @Test
    void aStatusFileCutShortOrEmptyLeavesTheStartTwoMinutes() throws Exception {
        for (var text : List.of("", "{\"phase\":\"starting\",\"pct\":0,")) {
            Files.writeString(statusFile(), text);
            assertEquals(1, start(NEVER).exit(), text);
            assertEquals("120", waited(), text);
        }
    }

    @Test
    void onceAnUpgradedReleaseHasAnsweredItsLaterStartsHaveTwoMinutesEvenIfTheUpgradeWasKilled() throws Exception {
        upgradeLeft("starting", "1.0.1");
        var before = status();

        var first = start(200);
        assertEquals(0, first.exit(), first.out());
        assertEquals("200", waited());
        before.addProperty("phase", "started");
        assertEquals(before, status());
        assertFalse(Files.exists(home.resolve("logs/upgrade-status.json.tmp")));

        assertEquals(1, start(NEVER).exit());
        assertEquals("120", waited());
    }

    @Test
    void anUpgradedReleaseThatHasNotAnsweredYetHasFourMinutesAgain() throws Exception {
        upgradeLeft("starting", "1.0.1");
        assertEquals(1, start(NEVER).exit());
        assertEquals("240", waited());
        assertEquals("starting", status().get("phase").getAsString());

        assertEquals(0, start(239).exit());
        assertEquals("239", waited());
    }

    @Test
    void theUpgradesOwnCheckGivesUpAfterFourMinutesOnAServerThatHangs() throws Exception {
        assertTheCheckKeepsFourMinutes("");
    }

    /** Where curl is missing the start does not wait, so this check alone holds the limit. */
    @Test
    void theUpgradesOwnCheckGivesUpAfterFourMinutesOnAServerThatHangsWhereCurlIsMissing() throws Exception {
        assertTheCheckKeepsFourMinutes(NO_CURL);
    }

    @Test
    void theHelpStatesTheLimitTheUpgradeKeeps() throws Exception {
        var help = bash(NEVER, repo().resolve("jclaw.sh").toString(), "help", "upgrade");

        assertEquals(0, help.exit(), help.out());
        assertTrue(help.out().contains("""
                  The database is copied to data/backups/ before the swap, and a release
                  that fails to answer /api/status within 4 minutes is rolled back
                  automatically — tree and database together.
                """), help.out());
    }

    // --- helpers ---

    private record Run(int exit, String out) {}

    private Run start(int answersAt) throws Exception {
        var script = Files.writeString(tmp.resolve("start.sh"), startScript());
        return bash(answersAt, script.toString(), "start");
    }

    /** The status file as an upgrade to {@code toVersion} last wrote it, in {@code phase}. */
    private void upgradeLeft(String phase, String toVersion) throws Exception {
        var script = script(List.of(), List.of("upgrade_status"), """
                UPGRADE_FROM=1.0.0 UPGRADE_TO=%s UPGRADE_STARTED=2026-12-25T10:00:00Z
                upgrade_status %s 0 "Starting %s…"
                """.formatted(toVersion, phase, toVersion));
        var run = bash(NEVER, "-c", script);
        assertEquals(0, run.exit(), run.out());
    }

    private void assertTheCheckKeepsFourMinutes(String clients) throws Exception {
        assertEquals("answered at 238\n", healthCheckOfAReleaseAnsweringAfter(230, clients));
        assertEquals("gave up at 240\n", healthCheckOfAReleaseAnsweringAfter(236, clients), "one answer inside the limit is not two");
        assertEquals("gave up at 240\n", healthCheckOfAReleaseAnsweringAfter(NEVER, clients));
    }

    private String healthCheckOfAReleaseAnsweringAfter(int answersAt, String clients) throws Exception {
        var run = bash(answersAt, "-c", script(START_SETTINGS, List.of("upgrade_health_ok", "upgrade_probe"),
                HANGING_CLIENTS + clients + """
                BACKEND_PORT=9000
                if upgrade_health_ok; then echo "answered at $SECONDS"; else echo "gave up at $SECONDS"; fi
                """));
        assertEquals(0, run.exit(), run.out());
        return run.out();
    }

    /** One run of this jclaw.sh's upgrade from 1.0.1 to a 1.0.2 whose first start is this jclaw.sh's too. */
    private Run upgradeToAReleaseAnsweringAfter(int answersAt) throws Exception {
        return upgradeToAReleaseAnsweringAfter(answersAt, "");
    }

    private Run upgradeToAReleaseAnsweringAfter(int answersAt, String replacedFunctions) throws Exception {
        var zip = tmp.resolve("jclaw-1.0.2.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var file : Map.of("jclaw/conf/application.conf", "application.version=1.0.2\n",
                    "jclaw/jclaw.sh", startScript()).entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        var upgrade = Files.writeString(tmp.resolve("upgrade.sh"), script(UPGRADE_SETTINGS, UPGRADE_FUNCTIONS, UPGRADE + replacedFunctions + "do_upgrade\n"));
        return bash(answersAt, upgrade.toString());
    }

    private String startScript() throws Exception {
        return script(START_SETTINGS, START_FUNCTIONS, "BACKEND_PORT=9000\n" + releaseFunctions + START);
    }

    /** A script holding jclaw.sh's own {@code settings} and {@code functions}, then {@code body}. */
    private String script(List<String> settings, List<String> functions, String body) throws Exception {
        var jclaw = Files.readString(repo().resolve("jclaw.sh"));
        return "#!/bin/bash\nset -euo pipefail\nSCRIPT_DIR='" + home + "'\nREAL_DIR='" + home + "'\nINVOKE=./jclaw.sh\n"
                + settings.stream().map(name -> find(jclaw, "(?m)^" + Pattern.quote(name) + "=.*\\n", name)).collect(Collectors.joining())
                + functions.stream().map(name -> find(jclaw, "(?ms)^" + Pattern.quote(name) + "\\(\\) \\{\\n.*?^\\}\\n", name))
                        .collect(Collectors.joining())
                + CLOCK + body;
    }

    private static String find(String script, String regex, String name) {
        var m = Pattern.compile(regex).matcher(script);
        assertTrue(m.find(), "jclaw.sh no longer defines " + name);
        return m.group();
    }

    private Run bash(int answersAt, String... args) throws Exception {
        var command = Stream.concat(Stream.of("/bin/bash"), Arrays.stream(args)).toList();
        var pb = new ProcessBuilder(command).directory(tmp.toFile()).redirectErrorStream(true);
        pb.environment().putAll(Map.of("ANSWERS_AT", Integer.toString(answersAt), "CALLS", tmp.resolve("calls").toString(),
                "WAITED", tmp.resolve("waited").toString(), "HELD", tmp.resolve("held").toString(), "ANSWERING", tmp.resolve("answering").toString(),
                "JCLAW_UPGRADE_ASSET_URL", tmp.resolve("jclaw-1.0.2.zip").toUri().toString()));
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(Duration.ofMinutes(2)), "the script hung");
        return new Run(p.exitValue(), out);
    }

    private String waited() throws Exception {
        return Files.readString(tmp.resolve("waited")).strip();
    }

    private List<String> calls() throws Exception {
        var log = tmp.resolve("calls");
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    private JsonObject status() throws Exception {
        return JsonParser.parseString(Files.readString(statusFile())).getAsJsonObject();
    }

    private Path statusFile() {
        return home.resolve("logs/upgrade-status.json");
    }

    private void write(String rel, String text) throws Exception {
        var file = home.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        if (rel.endsWith(".sh")) assertTrue(file.toFile().setExecutable(true));
    }

    private static Path repo() {
        return Path.of(Play.applicationPath.getAbsolutePath());
    }
}
