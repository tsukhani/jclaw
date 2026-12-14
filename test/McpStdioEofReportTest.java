import mcp.transport.McpStdioTransport;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * What a STDIO MCP server that closes stdout before it answers is reported as (JF-1061): {@code stdio EOF}, its exit
 * code, and the end of what it wrote to stderr, masked and fitted to the 500 characters {@code last_error} holds.
 */
class McpStdioEofReportTest extends UnitTest {

    private static final String HEAD = "stdio EOF (exit 1)";

    private static String reportOf(String script) throws Exception {
        return reportOf(script, Map.of(), List.of());
    }

    private static String reportOf(String script, Map<String, String> env, Collection<String> masked) throws Exception {
        var error = new CompletableFuture<Throwable>();
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", script), env, masked)) {
            transport.start(_ -> {}, error::complete);
            return error.get(10, TimeUnit.SECONDS).getMessage();
        }
    }

    @Test
    void anExitWithNothingOnStderrReportsTheExitCodeAlone() throws Exception {
        assertEquals("stdio EOF (exit 3)", reportOf("exit 3"));
    }

    @Test
    void theLastStderrLineFollowsTheExitCode() throws Exception {
        assertEquals(HEAD + "\ngetaddrinfo ENOTFOUND mcp.example.invalid",
                reportOf("echo 'getaddrinfo ENOTFOUND mcp.example.invalid' >&2; exit 1"));
    }

    @Test
    void blankStderrLinesAreLeftOut() throws Exception {
        assertEquals("stdio EOF (exit 2)\nfirst\nlast", reportOf("printf 'first\\n\\n   \\nlast\\n' >&2; exit 2"));
    }

    @Test
    void aTailThatJustFitsFiveHundredCharactersIsKeptWhole() throws Exception {
        var first = "a".repeat(239);
        var last = "b".repeat(241);
        var report = reportOf("printf '%s\\n%s\\n' \"$FIRST\" \"$LAST\" >&2; exit 1",
                Map.of("FIRST", first, "LAST", last), List.of());
        assertEquals(HEAD + "\n" + first + "\n" + last, report);
        assertEquals(500, report.length());
    }

    @Test
    void aTailOneCharacterOverDropsItsOldestLine() throws Exception {
        var first = "a".repeat(240);
        var last = "b".repeat(241);
        assertEquals(HEAD + "\n" + last, reportOf("printf '%s\\n%s\\n' \"$FIRST\" \"$LAST\" >&2; exit 1",
                Map.of("FIRST", first, "LAST", last), List.of()));
    }

    @Test
    void aLastLineLongerThanTheRoomKeepsItsEndBehindAnEllipsis() throws Exception {
        var line = "0123456789".repeat(60);
        var report = reportOf("printf '%s\\n' \"$LINE\" >&2; exit 1", Map.of("LINE", line), List.of());
        assertEquals(HEAD + "\n…" + line.substring(600 - 480), report);
        assertEquals(500, report.length());
    }

    @Test
    void theServersOwnEnvValuesAreMaskedAndOtherTextIsNot() throws Exception {
        var report = reportOf("echo \"server refused $SERVER_SECRET in $MODE from $WORKDIR\" >&2; exit 1",
                Map.of("SERVER_SECRET", "s3cr3t-value-123", "MODE", "prod", "WORKDIR", "/tmp/eof-report-dir"),
                List.of("s3cr3t-value-123", "prod"));
        assertEquals(HEAD + "\nserver refused [redacted] in prod from /tmp/eof-report-dir", report);
    }

    @Test
    void anEnvValueTheServerPrintsUrlEncodedIsMasked() throws Exception {
        assertEquals(HEAD + "\nGET https://h.example/[redacted]/items failed",
                reportOf("echo 'GET https://h.example/abc%2Bdef%2Fghi%3Djkl/items failed' >&2; exit 1",
                        Map.of(), List.of("abc+def/ghi=jkl")));
    }

    @Test
    void anEnvValueTheServerPrintsJsonEscapedIsMasked() throws Exception {
        assertEquals(HEAD + "\n{\"auth\":\"[redacted]\"}",
                reportOf("printf '%s\\n' '{\"auth\":\"pa\\\"ss\\\\word12\"}' >&2; exit 1",
                        Map.of(), List.of("pa\"ss\\word12")));
    }

    @Test
    void aKeyShapeInStderrIsMaskedThoughNoEnvValueNamesIt() throws Exception {
        var key = "ghp_" + "abcdefghijklmnopqrstuvwxyz0123456789";
        assertEquals(HEAD + "\npushed with [redacted]",
                reportOf("echo \"pushed with $KEY\" >&2; exit 1", Map.of("KEY", key), List.of()));
    }

    @Test
    void aProcessThatClosesStdoutButKeepsRunningIsReportedWithoutAnExitCode() throws Exception {
        assertEquals("stdio EOF\nclosed stdout",
                reportOf("exec 1>&-; echo 'closed stdout' >&2; exec 2>&-; sleep 5"));
    }
}
