import org.h2.tools.Shell;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * JF-1395: an install opens its H2 file with {@code WRITE_DELAY=0}. At H2's 500 ms default, a process killed shortly
 * after a large commit brought that transaction back partly applied (h2database#4673). The suite runs H2 in memory,
 * so each test opens a temporary file database with the URL {@code conf/application.conf} gives the profile.
 */
class H2WriteDelayTest extends UnitTest {

    /**
     * Writes 5,000 rows in ten commits, then one transaction of 500 inserts, 714 updates and 346 deletes, and halts its
     * JVM, as {@code kill -9} would, the given number of milliseconds after that commit returns. The rows are wide and
     * some hold large values: a narrower transaction came back whole or lost whole, never partly applied.
     */
    private static final String WRITER = """
            import java.sql.*;

            public class Writer {
                public static void main(String[] a) throws Exception {
                    try (Connection c = DriverManager.getConnection(a[0], "", "")) {
                        c.setAutoCommit(false);
                        try (Statement s = c.createStatement()) {
                            s.execute("CREATE TABLE t(id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(200) NOT NULL,"
                                    + " body CLOB, bin BLOB, c1 VARCHAR(100), c2 VARCHAR(100), c3 VARCHAR(100),"
                                    + " c4 VARCHAR(100), c5 VARCHAR(100), c6 VARCHAR(100))");
                            s.execute("CREATE INDEX t_name ON t(name)");
                            s.execute("CREATE TABLE child(id BIGINT PRIMARY KEY, t_id BIGINT REFERENCES t(id))");
                        }
                        try (var p = c.prepareStatement("INSERT INTO t(name, body, bin, c1, c2, c3, c4, c5, c6)"
                                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                            for (int i = 0; i < 5000; i++) {
                                p.setString(1, "row-" + i);
                                p.setString(2, i % 100 == 0 ? "x".repeat(200_000) + i : "body " + i);
                                p.setBytes(3, ("bin" + i).repeat(i % 50 == 0 ? 20_000 : 1).getBytes());
                                for (int k = 4; k <= 9; k++) p.setString(k, "column " + k + " of row " + i);
                                p.addBatch();
                                if (i % 500 == 499) { p.executeBatch(); c.commit(); }
                            }
                        }
                        try (Statement s = c.createStatement()) {
                            s.execute("INSERT INTO child SELECT id, id FROM t WHERE MOD(id, 10) = 0");
                            s.execute("UPDATE t SET name = name || '-u' WHERE MOD(id, 7) = 0");
                            s.execute("DELETE FROM t WHERE MOD(id, 13) = 0 AND id NOT IN (SELECT t_id FROM child)");
                        }
                        c.commit();
                        System.out.println("committed");
                        System.out.flush();
                        Thread.sleep(Long.parseLong(a[1]));
                        Runtime.getRuntime().halt(0);
                    }
                }
            }
            """;

    @TempDir Path tmp;

    @ParameterizedTest
    @ValueSource(strings = {ShippedDbUrl.PROD, ShippedDbUrl.DEV})
    void aStartedInstallOpensItsDatabaseWithNoWriteDelay(String profile) throws Exception {
        try (var c = open(ShippedDbUrl.under(tmp, ShippedDbUrl.forProfile(profile)))) {
            assertEquals("0", writeDelay(c));
        }
    }

    @Test
    void withoutTheSettingH2OpensTheFileAtItsHalfSecondDefault() throws Exception {
        // The control: proves the reading above comes from the URL's setting, not from H2's default.
        try (var c = open(ShippedDbUrl.withoutWriteDelay(ShippedDbUrl.under(tmp, ShippedDbUrl.forProfile(ShippedDbUrl.PROD))))) {
            assertEquals("500", writeDelay(c));
        }
    }

    @Test
    void aToolOpeningTheFileWithoutTheSettingKeepsNoWriteDelay() throws Exception {
        // jclaw.sh reset, H2Maintenance and the upgrade rehearsal open the file with URLs of their own, none naming
        // WRITE_DELAY, and an edited conf/application.conf an upgrade keeps may not name it either.
        var shipped = ShippedDbUrl.under(tmp, ShippedDbUrl.forProfile(ShippedDbUrl.PROD));
        var tool = ShippedDbUrl.withoutWriteDelay(shipped);
        try (var app = open(shipped); var attached = open(tool)) {
            assertEquals("0", writeDelay(attached));
            assertEquals("0", writeDelay(app));
        }
        // H2 stores the value in the file, so a URL without it opens the file later at 0 too.
        try (var offline = open(tool)) {
            assertEquals("0", writeDelay(offline));
        }
    }

    @Test
    void aProcessKilledShortlyAfterALargeCommitBringsTheTransactionBackWhole() throws Exception {
        var url = ShippedDbUrl.under(tmp, ShippedDbUrl.forProfile(ShippedDbUrl.PROD));
        var source = Files.writeString(tmp.resolve("Writer.java"), WRITER);
        var out = tmp.resolve("writer.out");
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        // 200 ms falls inside the window: at H2's default every halt from 50 to 550 ms came back partly applied.
        var writer = new ProcessBuilder(java, "-Dh2.bindAddress=127.0.0.1", "-cp", h2Jar(), source.toString(), url, "200")
                .directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(out.toFile()).start();
        assertTrue(writer.waitFor(120, TimeUnit.SECONDS), "the writer hung");
        assertEquals(List.of("committed"), Files.readAllLines(out), "the writer must commit before it halts");

        try (var c = open(url)) {
            // Applied whole: 346 rows deleted from 5,000, 38 multiples of 13 kept for their child rows, 665 of the 714
            // updated rows still there, and all 500 child rows. Partly applied read "rows 4819, ..., child 500".
            assertEquals("rows 4654, multiples of 13 left 38, updated 665, child 500", lastTransaction(c));
        }
    }

    private static String lastTransaction(Connection c) throws SQLException {
        try (var s = c.prepareStatement("SELECT COUNT(*), SUM(CASE WHEN MOD(id, 13) = 0 THEN 1 ELSE 0 END),"
                + " SUM(CASE WHEN name LIKE '%-u' THEN 1 ELSE 0 END), (SELECT COUNT(*) FROM child) FROM t");
             var rs = s.executeQuery()) {
            assertTrue(rs.next(), "no row from the count");
            return "rows %d, multiples of 13 left %d, updated %d, child %d"
                    .formatted(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4));
        }
    }

    private static String writeDelay(Connection c) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'WRITE_DELAY'");
             var rs = s.executeQuery()) {
            assertTrue(rs.next(), "H2 reported no WRITE_DELAY");
            return rs.getString(1);
        }
    }

    /** The H2 jar the application runs on. */
    private static String h2Jar() throws Exception {
        return Path.of(Shell.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static Connection open(String url) throws SQLException {
        return DriverManager.getConnection(url, "", "");
    }
}
