import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * What {@code jclaw.sh start} tells the operator when the server exits while it starts. The script runs as written in a
 * scratch install whose {@code play} writes what a real one logged, then names a server that is gone.
 */
class StartFailureScriptTest extends UnitTest {

    /** H2 2.6.260 on a file with one zeroed page, as JF-1817's copy logged it. */
    private static final String DAMAGED_PAGE = """
            org.hibernate.exception.GenericJDBCException: Error accessing index information: MESSAGE
            Caused by: org.h2.mvstore.MVStoreException: File corrupted in chunk 570, expected page length 4..3072, got 0 [2.6.260/6]
            \tat org.h2.mvstore.DataUtils.newMVStoreException(DataUtils.java:998)
            """;

    /** The same H2 on a file whose header is gone: the boot check reports it as a refused connection. */
    private static final String DAMAGED_HEADER = """
            ERROR ~ What broke: The database refused the connection JClaw needs to start: File corrupted while reading record: "retry:./data/jclaw.mv.db". Possible solution: use the recovery tool [90030-260]

            What to check: That the database is running and reachable.

            How to retry: Fix the database or the connection settings, then start JClaw again.
            """;

    private static final String LOCKED = """
            ERROR ~ What broke: The database refused the connection JClaw needs to start: Database may be already in use: "./data/jclaw.mv.db" [90020-260]

            What to check: That no other instance holds it.

            How to retry: Stop the other instance, then start JClaw again.
            """;

    private static final List<String> THE_WAY_BACK = List.of(
            "       The database file is damaged. To get JClaw running again:",
            "         ./jclaw.sh repair",
            "         ./jclaw.sh start",
            "       The repair rebuilds the database from what can still be read, and keeps the damaged file in data/",
            "       until you clean it up. Or put back a backup, which loses everything newer: './jclaw.sh backup --list'",
            "       names them, and './jclaw.sh restore <backup id>' takes the place of the repair.");

    private static final List<String> THE_BACKUP_FIRST = List.of(
            "       The database file is damaged, and JClaw cannot open it at all.",
            "       If you have a backup, put it back. Everything newer than the backup is lost:",
            "         ./jclaw.sh backup --list",
            "         ./jclaw.sh restore <backup id>",
            "         ./jclaw.sh start",
            "       Without one, run './jclaw.sh repair' before the start. With this damage a repair often gets nothing back,",
            "       and JClaw then starts empty. It keeps the damaged file in data/ for another attempt.");

    @TempDir
    Path tmp;

    @BeforeEach
    void anInstall() throws Exception {
        Files.copy(Path.of(Play.applicationPath.getAbsolutePath()).resolve("jclaw.sh"), tmp.resolve("jclaw.sh"));
        write("certs/.env", "PLAY_SECRET=test\n");
        write("conf/application.conf", "application.secret=${PLAY_SECRET}\n");
        write("precompiled/classes.jar", "");
        Files.createDirectories(tmp.resolve("public/spa"));
        Files.createDirectories(tmp.resolve("logs"));
        // `play start` appends to logs/system.out, and `play run` prints to where the script sends it.
        var play = write("play", """
                #!/bin/sh
                case "$1" in
                    start) cat this-start >> logs/system.out; sh -c 'echo $$' > server.pid ;;
                    run) cat this-start ;;
                esac
                """);
        assertTrue(play.toFile().setExecutable(true));
    }

    @Test
    void aStartThatFailsOnADamagedPageNamesTheRepair() throws Exception {
        assertEquals(THE_WAY_BACK, explanation(start(DAMAGED_PAGE)));
    }

    @Test
    void aStartThatCannotOpenTheFileAtAllNamesTheBackupBeforeTheRepair() throws Exception {
        assertEquals(THE_BACKUP_FIRST, explanation(start(DAMAGED_HEADER)));
    }

    /** H2 puts the damaged page it stumbled on behind the refusal to open, as a second cause. */
    @Test
    void aFileThatCannotBeOpenedOverADamagedPageStillNamesTheBackupFirst() throws Exception {
        assertEquals(THE_BACKUP_FIRST, explanation(start(DAMAGED_HEADER + DAMAGED_PAGE)));
    }

    @Test
    void aDevelopmentStartThatFailsOnADamagedPageNamesTheRepair() throws Exception {
        // --dev runs in a git checkout alone.
        var init = new ProcessBuilder("git", "init", "--quiet", tmp.toString()).inheritIO().start();
        assertEquals(0, init.waitFor());

        assertEquals(THE_WAY_BACK, explanation(start(DAMAGED_PAGE, "--dev", "--backend-only")));
        assertEquals(THE_BACKUP_FIRST, explanation(start(DAMAGED_HEADER, "--dev", "--backend-only")));
    }

    @Test
    void aStartThatFailsForAnotherReasonSaysThatReasonAlone() throws Exception {
        assertEquals(List.of("       What JClaw reported:",
                "         What broke: The database refused the connection JClaw needs to start: Database may be already in use: \"./data/jclaw.mv.db\" [90020-260]",
                "         ", "         What to check: That no other instance holds it.",
                "         ", "         How to retry: Stop the other instance, then start JClaw again."), explanation(start(LOCKED)));
        assertEquals(List.of(), explanation(start("java.net.BindException: Address already in use\n")));
    }

    /** logs/system.out keeps every earlier start's output. */
    @Test
    void whatAnEarlierStartLoggedIsNotThisStartsReason() throws Exception {
        write("logs/system.out", DAMAGED_PAGE + LOCKED);

        assertEquals(List.of(), explanation(start("java.net.BindException: Address already in use\n")));
    }

    // --- helpers ---

    /** The lines between the failure and the log's tail. */
    private static List<String> explanation(List<String> out) {
        var failed = out.stream().filter(line -> line.startsWith("Error: Play backend exited during startup (pid ")).findFirst();
        assertTrue(failed.isPresent(), String.join("\n", out));
        var after = out.subList(out.indexOf(failed.get()) + 1, out.size());
        var tail = after.stream().filter(line -> line.startsWith("       Last lines of logs/")).findFirst();
        assertTrue(tail.isPresent(), String.join("\n", out));
        return after.subList(0, after.indexOf(tail.get()));
    }

    private List<String> start(String logged, String... options) throws Exception {
        write("this-start", logged);
        int port;
        try (var free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        var command = new ArrayList<>(List.of("/bin/bash", "jclaw.sh", "--backend-port", Integer.toString(port)));
        command.addAll(List.of(options));
        command.add("start");
        var start = new ProcessBuilder(command).directory(tmp.toFile()).redirectErrorStream(true);
        start.environment().put("JCLAW_AOT", "off");
        start.environment().remove("JCLAW_INSTALL_PATH");
        start.environment().remove("PLAY_SECRET");
        var p = start.start();
        p.getOutputStream().close();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(Duration.ofSeconds(30)), "the start hung");
        assertEquals(1, p.exitValue(), out);
        return out.lines().toList();
    }

    private Path write(String rel, String text) throws Exception {
        var file = tmp.resolve(rel);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }
}
