import com.google.gson.Gson;
import com.tngtech.archunit.lang.ArchRule;
import memory.graph.RunLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.database.CredentialCopies;
import services.database.DatabaseHealth;
import services.database.H2Maintenance;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * The maintenance engine against real H2 files in a temp directory (JCLAW-1165). The
 * damage fixture is a good file with its last block zeroed: Recover then stages fewer rows
 * than the file held, which is the observable form of the incident this engine exists for.
 * Every test that claims a repair or a cleanup happened checks the directory, not the
 * return value alone.
 */
class H2MaintenanceTest extends UnitTest {

    private static final int BLOCK = 4096;
    private static final int NOTES = 3000;
    private static final String RESTORED_AT = "20260909T100000Z";
    private static final String PRE_RESTORE_DB = "jclaw.mv.db.pre-restore-" + RESTORED_AT;
    private static final String PRE_RESTORE_GRAPH = "memory-graph.pre-restore-" + RESTORED_AT;

    @TempDir
    Path tmp;

    /** A file database shaped like the incident's: an ENUM column beside a bulky table. */
    private static void buildDatabase(Path dir, int notes) throws SQLException {
        try (var c = open(dir); var s = c.createStatement()) {
            s.execute("CREATE TABLE prompt(id BIGINT PRIMARY KEY, category ENUM('CODING','WRITING','OTHER') NOT NULL, title VARCHAR(100))");
            s.execute("CREATE TABLE note(id BIGINT PRIMARY KEY, body VARCHAR(20000))");
            var body = "lorem ipsum ".repeat(1500);
            try (var p = c.prepareStatement("INSERT INTO note VALUES(?, ?)")) {
                for (int i = 0; i < notes; i++) {
                    p.setLong(1, i);
                    p.setString(2, i + " " + body);
                    p.executeUpdate();
                }
            }
            s.execute("INSERT INTO prompt VALUES(1,'WRITING','a'),(2,'OTHER','b'),(3,'CODING','c')");
            s.execute("SHUTDOWN COMPACT");
        }
    }

    private static Connection open(Path dir) throws SQLException {
        return DriverManager.getConnection("jdbc:h2:file:" + dir.toAbsolutePath().resolve("jclaw") + ";MODE=MYSQL", "", "");
    }

    private static long count(Path dir, String table) throws SQLException {
        try (var c = open(dir); var s = c.createStatement(); var rs = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** Rows in {@code table}, or 0 when the rebuild never created it. */
    private static long rowsOrNone(Path dir, String table) throws SQLException {
        try (var c = open(dir); var s = c.createStatement(); var rs = s.executeQuery(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = '" + table + "'")) {
            rs.next();
            if (rs.getLong(1) == 0) {
                return 0;
            }
        }
        return count(dir, table);
    }

    private static List<String> categories(Path dir) throws SQLException {
        var out = new ArrayList<String>();
        try (var c = open(dir); var s = c.createStatement(); var rs = s.executeQuery("SELECT category FROM prompt ORDER BY id")) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private static void zero(Path file, long fromBlock, long toBlock) throws Exception {
        try (var ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.position(fromBlock * BLOCK);
            ch.write(ByteBuffer.wrap(new byte[(int) ((toBlock - fromBlock) * BLOCK)]));
        }
    }

    private static Path dataFile(Path dir) {
        return dir.resolve(H2Maintenance.DATA_FILE);
    }

    private static List<String> names(Path dir) throws Exception {
        try (var s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    // ---- backup and restore ----

    @Test
    void anOnlineBackupValidatesAndRestoresRowForRow() throws Exception {
        var src = Files.createDirectories(tmp.resolve("src"));
        buildDatabase(src, 50);
        var zip = tmp.resolve("online.zip");
        try (var c = open(src)) {
            H2Maintenance.backupOnline(c, zip);
        }

        var check = H2Maintenance.validateBackup(zip);
        assertTrue(check.ok(), check.reason());
        assertTrue(check.dbBytes() > 0);

        var dst = Files.createDirectories(tmp.resolve("dst"));
        var result = H2Maintenance.restore(zip, dst, RESTORED_AT);
        assertNull(result.preRestoreCopy(), "nothing to displace in an empty directory");
        assertEquals(50, count(dst, "note"));
        assertEquals(List.of("WRITING", "OTHER", "CODING"), categories(dst));
    }

    @Test
    void anOfflineBackupOfAClosedFileRestoresTheSameWay() throws Exception {
        var src = Files.createDirectories(tmp.resolve("src"));
        buildDatabase(src, 20);
        var zip = tmp.resolve("offline.zip");
        H2Maintenance.backupOffline(src, zip);
        assertTrue(H2Maintenance.validateBackup(zip).ok());

        var dst = Files.createDirectories(tmp.resolve("dst"));
        H2Maintenance.restore(zip, dst, RESTORED_AT);
        assertEquals(20, count(dst, "note"));
    }

    @Test
    void restoringOverALiveFileKeepsItAsThePreRestoreCopy() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 10);
        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);
        // Grow the live file past the backup so the displaced copy is distinguishable.
        try (var c = open(dir); var s = c.createStatement()) {
            s.execute("INSERT INTO note VALUES(999, 'after the backup')");
        }
        assertEquals(11, count(dir, "note"));

        var result = H2Maintenance.restore(zip, dir, RESTORED_AT);
        assertEquals(PRE_RESTORE_DB, result.preRestoreCopy());
        assertTrue(Files.exists(dir.resolve(PRE_RESTORE_DB)));
        assertEquals(10, count(dir, "note"), "the restored file is the backup's, not the displaced one");
        assertFalse(Files.exists(dir.resolve(H2Maintenance.LOCK_FILE)), "a stale lock would block the next boot");
    }

    @Test
    void aFileThatIsNotABackupIsRefusedAndNothingOnDiskChanges() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var beforeSha = H2Maintenance.sha256(dataFile(dir));
        var beforeNames = names(dir);

        var text = tmp.resolve("notes.txt");
        Files.writeString(text, "not a zip");
        assertEquals("not a zip archive", H2Maintenance.validateBackup(text).reason());

        var wrongEntry = tmp.resolve("wrong.zip");
        try (var z = new ZipOutputStream(Files.newOutputStream(wrongEntry))) {
            z.putNextEntry(new ZipEntry("readme.txt"));
            z.write("hello".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        assertTrue(H2Maintenance.validateBackup(wrongEntry).reason().contains("no jclaw.mv.db"));

        var fakeDb = tmp.resolve("fake.zip");
        try (var z = new ZipOutputStream(Files.newOutputStream(fakeDb))) {
            z.putNextEntry(new ZipEntry(H2Maintenance.DATA_FILE));
            z.write("PK not an mvstore".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        assertTrue(H2Maintenance.validateBackup(fakeDb).reason().contains("not an H2 database"));

        for (var bad : List.of(text, wrongEntry, fakeDb)) {
            assertThrows(IllegalArgumentException.class, () -> H2Maintenance.restore(bad, dir, RESTORED_AT));
        }
        assertEquals(beforeNames, names(dir), "a refused restore leaves no staging file behind");
        assertEquals(beforeSha, H2Maintenance.sha256(dataFile(dir)));
    }

    // ---- a copy taken while writes landed (JF-311) ----

    @Test
    void theModeledCopyKeepsAWriteAndEveryRowItShowedAcrossAReopen() throws Exception {
        var extract = BackupFixtures.extractDatabase(BackupFixtures.aCopyTakenWhileWritesLanded(tmp), tmp.resolve("as-is"));
        long shown;
        // One session: under H2 2.5.252 the first read-write open was the one whose writes the next open dropped.
        try (var c = open(extract); var s = c.createStatement()) {
            try (var rs = s.executeQuery("SELECT COUNT(*) FROM t")) {
                rs.next();
                shown = rs.getLong(1);
            }
            s.execute("INSERT INTO t VALUES(-1, 'a write after the open')");
            try (var rs = s.executeQuery("SELECT COUNT(*) FROM t")) {
                rs.next();
                assertEquals(shown + 1, rs.getLong(1), "the session sees its own write");
            }
        }
        assertEquals(shown + 1, count(extract, "t"), "H2 drops this copy's write at the next open again, as 2.5.252 did"
                + " (JF-311): the write-check tests stand in for that fault through setWriteCheckForTest, so make this"
                + " copy their fixture again");
    }

    @Test
    void aRestoreFromACopyTakenWhileWritesLandedKeepsLaterWritesAndEveryRowItShowed() throws Exception {
        var zip = BackupFixtures.aCopyTakenWhileWritesLanded(tmp);
        var shown = H2Maintenance.referenceCounts(BackupFixtures.extractDatabase(zip, tmp.resolve("read-only"))).counts().get("PUBLIC.T");

        var dir = Files.createDirectories(tmp.resolve("restored"));
        H2Maintenance.restore(zip, dir, RESTORED_AT);
        assertEquals(shown, count(dir, "t"), "the restore holds every row the backup showed");
        try (var c = open(dir); var s = c.createStatement()) {
            s.execute("INSERT INTO t VALUES(-1, 'a write after the restore')");
        }
        assertEquals(shown + 1, count(dir, "t"), "a write after the restore is still there at the next open");
        assertEquals(shown + 1, count(dir, "t"), "and at the one after");
    }

    @Test
    void aRestoreLeavesTheRewriteInPlaceAndNoScratchFileBeside() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 10);
        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);

        var result = H2Maintenance.restore(zip, dir, RESTORED_AT);

        assertEquals(List.of("credential-encryption.json", H2Maintenance.DATA_FILE, PRE_RESTORE_DB, H2Maintenance.GRAPH_DIR), names(dir), "no extract, rewrite or check copy is left beside the data file");
        assertEquals(2, result.tables());
        assertEquals(Files.size(dataFile(dir)), result.restoredBytes());
        assertEquals(Files.size(dir.resolve(PRE_RESTORE_DB)), result.backupBytes(),
                "the backup's file is the one it was taken from, byte for byte in size");
        assertEquals(10, count(dir, "note"));
        assertEquals(List.of("WRITING", "OTHER", "CODING"), categories(dir));
    }

    @Test
    void theWriteCheckPassesTheModeledCopyAndAGoodBackupAndChangesNeither() throws Exception {
        var data = Files.createDirectories(tmp.resolve("data"));
        var torn = BackupFixtures.aCopyTakenWhileWritesLanded(tmp);
        var tornSha = H2Maintenance.sha256(torn);
        var src = Files.createDirectories(tmp.resolve("src"));
        buildDatabase(src, 20);
        var good = tmp.resolve("good.zip");
        try (var c = open(src)) {
            H2Maintenance.backupOnline(c, good);
        }
        var goodSha = H2Maintenance.sha256(good);

        var passed = new H2Maintenance.WriteCheck(H2Maintenance.Outcome.PASSED, "a copy of it kept a test write across a reopen");
        assertEquals(passed, H2Maintenance.checkKeepsWrites(torn, data));
        assertEquals(passed, H2Maintenance.checkKeepsWrites(good, data));

        assertEquals(tornSha, H2Maintenance.sha256(torn));
        assertEquals(goodSha, H2Maintenance.sha256(good));
        assertEquals(List.of(), names(data), "the throwaway copy goes whatever the outcome");
    }

    @Test
    void theWriteCheckSaysWhyACopyFailedOrCouldNotBeMade() throws Exception {
        var data = Files.createDirectories(tmp.resolve("data"));
        var noDatabase = tmp.resolve("no-db.zip");
        try (var z = new ZipOutputStream(Files.newOutputStream(noDatabase))) {
            z.putNextEntry(new ZipEntry("readme.txt"));
            z.write("hello".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        assertEquals(new H2Maintenance.WriteCheck(H2Maintenance.Outcome.FAILED, "the archive holds no jclaw.mv.db"),
                H2Maintenance.checkKeepsWrites(noDatabase, data));

        var notAStore = tmp.resolve("not-a-store.zip");
        try (var z = new ZipOutputStream(Files.newOutputStream(notAStore))) {
            z.putNextEntry(new ZipEntry(H2Maintenance.DATA_FILE));
            z.write("H:2,but nothing after it".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        var unopenable = H2Maintenance.checkKeepsWrites(notAStore, data);
        assertEquals(H2Maintenance.Outcome.FAILED, unopenable.outcome());
        assertTrue(unopenable.detail().startsWith("a copy of it would not take a write: "), unopenable.detail());

        var aFileWhereTheDataDirectoryShouldBe = Files.writeString(tmp.resolve("not-a-dir"), "x");
        var notRun = H2Maintenance.checkKeepsWrites(notAStore, aFileWhereTheDataDirectoryShouldBe);
        assertEquals(H2Maintenance.Outcome.NOT_RUN, notRun.outcome());
        assertTrue(notRun.detail().startsWith("the copy could not be unpacked: "), notRun.detail());
        assertEquals(List.of(), names(data));
    }

    @Test
    void aBackupThatFailedTheCheckIsRenamedOnceSoEveryListingSaysSo() throws Exception {
        var backups = Files.createDirectories(tmp.resolve("backups"));
        var zip = Files.copy(BackupFixtures.aCopyTakenWhileWritesLanded(tmp), backups.resolve("jclaw-20261111T202739Z.zip"));

        var marked = H2Maintenance.markCheckFailed(zip);

        assertEquals("jclaw-20261111T202739Z" + H2Maintenance.CHECK_FAILED_SUFFIX, marked.getFileName().toString());
        assertEquals(marked, H2Maintenance.markCheckFailed(marked), "marking twice keeps the one name");
        assertEquals(List.of("jclaw-20261111T202739Z.check-failed.zip"),
                H2Maintenance.listBackups(backups).stream().map(H2Maintenance.BackupFile::name).toList());
        assertTrue(H2Maintenance.checkFailed(marked.getFileName().toString()));
        assertFalse(H2Maintenance.checkFailed("jclaw-20261111T202739Z.zip"));
        assertTrue(H2Maintenance.validateBackup(marked).ok(), "a marked backup is still a backup, and restores");
    }

    @Test
    void theOfflineBackupCommandChecksItsCopyAndMarksOneThatFails() throws Exception {
        var out = new ByteArrayOutputStream();
        var print = new PrintStream(out, true, StandardCharsets.UTF_8);

        var good = Files.createDirectories(tmp.resolve("good"));
        buildDatabase(good, 3);
        var goodZip = tmp.resolve("good.zip");
        assertEquals(0, H2Maintenance.run(new String[]{"backup", good.toString(), goodZip.toString()}, print));
        assertEquals("checked: a copy of it kept a test write across a reopen", lastLine(out));

        // A closed file that is itself the modeled copy: its offline backup copies it as it is, and the check H2 2.6.260
        // passes on it answers as it did under 2.5.252.
        var torn = BackupFixtures.extractDatabase(BackupFixtures.aCopyTakenWhileWritesLanded(tmp), tmp.resolve("torn"));
        var tornZip = tmp.resolve("torn-backup.zip");
        out.reset();
        H2Maintenance.setWriteCheckForTest(zip -> zip.equals(tornZip) ? H2Maintenance.REOPENED_WITHOUT_THE_WRITE : null);
        try {
            assertEquals(1, H2Maintenance.run(new String[]{"backup", torn.toString(), tornZip.toString()}, print));
        } finally {
            H2Maintenance.setWriteCheckForTest(null);
        }
        assertFalse(Files.exists(tornZip));
        assertTrue(Files.exists(tmp.resolve("torn-backup" + H2Maintenance.CHECK_FAILED_SUFFIX)));
        assertEquals("check failed: a copy of it reopened at an older version, without the write made to it. Restoring it"
                + " with 'restore' still works, because a restore rewrites the database first; opened directly, it drops"
                + " new writes.", lastLine(out));

        var restored = Files.createDirectories(tmp.resolve("restored"));
        out.reset();
        assertEquals(0, H2Maintenance.run(new String[]{"restore", restored.toString(),
                tmp.resolve("torn-backup" + H2Maintenance.CHECK_FAILED_SUFFIX).toString(), RESTORED_AT}, print));
        assertTrue(lastLine(out).matches("restored jclaw\\.mv\\.db \\([0-9.]+ [KM]?B, rewritten from the backup's [0-9.]+ [KM]?B;"
                + " 1 table checked row for row, and a test write kept across a reopen\\)"), lastLine(out));
    }

    private static String lastLine(ByteArrayOutputStream out) {
        var lines = out.toString(StandardCharsets.UTF_8).strip().split("\n");
        return lines[lines.length - 1];
    }

    // ---- the memory graph beside the database ----

    private static List<String> zipNames(Path zip) throws Exception {
        try (var z = new ZipFile(zip.toFile())) {
            return z.stream().map(ZipEntry::getName).toList();
        }
    }

    private static void graphFile(Path dataDir, String rel, String content) throws Exception {
        var file = dataDir.resolve(H2Maintenance.GRAPH_DIR).resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    @Test
    void aBackupCarriesEachAgentsGraphFilesAndNothingElseFromTheGraphRoot() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        graphFile(dir, "12/term.jsonl", "{\"id\":\"t\"}\n");
        graphFile(dir, "12/evidence.jsonl", "{\"id\":\"e\"}\n");
        graphFile(dir, "3/term.jsonl", "{\"id\":\"t3\"}\n");
        graphFile(dir, "3.staging/term.jsonl", "half-written");
        graphFile(dir, "notes/term.jsonl", "not an agent");

        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);

        assertEquals(List.of(H2Maintenance.DATA_FILE, "memory-graph/12/evidence.jsonl",
                "memory-graph/12/term.jsonl", "memory-graph/3/term.jsonl"), zipNames(zip));
        assertTrue(H2Maintenance.validateBackup(zip).ok());
    }

    @Test
    void aBackupCarriesAnAgentsRunLedgerAndRestoreBringsItBackByteIdentical() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var ledger = RunLedger.document(List.of(new RunLedger.Entry("run@7e3f0a1b2c4d", 12,
                "memory:506", "sha256:00", RunLedger.Outcome.WRITTEN, "tev1", "sha256:11",
                "cert@4d2c9a7b1e30", "v3@000000000000", "x@000000000000", true, List.of())));
        graphFile(dir, "12/term.jsonl", "");
        graphFile(dir, "12/" + RunLedger.FILE_NAME, ledger);

        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);
        assertTrue(zipNames(zip).contains("memory-graph/12/ledger.jsonl"), zipNames(zip).toString());

        var file = dir.resolve(H2Maintenance.GRAPH_DIR).resolve("12/ledger.jsonl");
        Files.writeString(file, "after the backup\n");
        H2Maintenance.restore(zip, dir, RESTORED_AT);

        assertArrayEquals(ledger.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(file));
    }

    @Test
    void aBackupWithNoGraphIsTheDatabaseAlone() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);
        assertEquals(List.of(H2Maintenance.DATA_FILE), zipNames(zip));
        assertTrue(H2Maintenance.validateBackup(zip).ok());
    }

    @Test
    void restoreBringsBackTheGraphAndKeepsTheDisplacedOne() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        graphFile(dir, "4/term.jsonl", "backed up\n");
        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);
        Files.writeString(dir.resolve("memory-graph/4/term.jsonl"), "after the backup\n");
        graphFile(dir, "9/term.jsonl", "only live\n");

        H2Maintenance.restore(zip, dir, RESTORED_AT);

        var graph = dir.resolve(H2Maintenance.GRAPH_DIR);
        assertEquals("backed up\n", Files.readString(graph.resolve("4/term.jsonl")));
        assertFalse(Files.exists(graph.resolve("9")), "the restored graph is the backup's alone");
        var displaced = dir.resolve(PRE_RESTORE_GRAPH);
        assertEquals("after the backup\n", Files.readString(displaced.resolve("4/term.jsonl")));
        assertEquals("only live\n", Files.readString(displaced.resolve("9/term.jsonl")));
        assertEquals(5, count(dir, "note"));
    }

    @Test
    void anArchiveWithNoGraphRestoresAnEmptyGraph() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);
        graphFile(dir, "4/term.jsonl", "after the backup\n");

        H2Maintenance.restore(zip, dir, RESTORED_AT);

        assertEquals(List.of(), names(dir.resolve(H2Maintenance.GRAPH_DIR)));
        assertTrue(Files.exists(dir.resolve(PRE_RESTORE_GRAPH).resolve("4/term.jsonl")));
    }

    @Test
    void aGraphEntryThatEscapesTheGraphIsRefusedAndNothingOnDiskChanges() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var good = tmp.resolve("good.zip");
        H2Maintenance.backupOffline(dir, good);
        var evil = tmp.resolve("evil.zip");
        try (var in = new ZipFile(good.toFile());
             var out = new ZipOutputStream(Files.newOutputStream(evil))) {
            var db = in.getEntry(H2Maintenance.DATA_FILE);
            out.putNextEntry(new ZipEntry(H2Maintenance.DATA_FILE));
            try (var s = in.getInputStream(db)) {
                s.transferTo(out);
            }
            out.closeEntry();
            out.putNextEntry(new ZipEntry("memory-graph/../x"));
            out.write("escaped".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        var beforeSha = H2Maintenance.sha256(dataFile(dir));
        var beforeNames = names(dir);

        assertFalse(H2Maintenance.validateBackup(evil).ok(), "refused before the instance would stop");
        assertThrows(IllegalArgumentException.class, () -> H2Maintenance.restore(evil, dir, RESTORED_AT));

        assertEquals(beforeNames, names(dir));
        assertEquals(beforeSha, H2Maintenance.sha256(dataFile(dir)));
        assertFalse(Files.exists(dir.resolve("x")));
    }

    /** The database from {@code good} plus one graph entry named {@code name}. */
    private Path withGraphEntry(Path good, String name) throws Exception {
        var zip = tmp.resolve("extra-" + System.nanoTime() + ".zip");
        try (var in = new ZipFile(good.toFile());
             var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry(H2Maintenance.DATA_FILE));
            try (var s = in.getInputStream(in.getEntry(H2Maintenance.DATA_FILE))) {
                s.transferTo(out);
            }
            out.closeEntry();
            out.putNextEntry(new ZipEntry(name));
            out.write("x\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return zip;
    }

    @Test
    void aGraphEntryNameThatIsNoPathIsRefusedRatherThanThrown() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var good = tmp.resolve("good.zip");
        H2Maintenance.backupOffline(dir, good);

        var check = H2Maintenance.validateBackup(withGraphEntry(good, "memory-graph/4/a\0b.jsonl"));

        assertFalse(check.ok());
        assertTrue(check.reason().startsWith("unsafe graph entry"), check.reason());
    }

    @Test
    void aDotDotInsideAGraphFileNameIsNoEscapeAndRestores() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var good = tmp.resolve("good.zip");
        H2Maintenance.backupOffline(dir, good);
        var zip = withGraphEntry(good, "memory-graph/4/notes..jsonl");

        assertTrue(H2Maintenance.validateBackup(zip).ok());
        H2Maintenance.restore(zip, dir, RESTORED_AT);

        assertEquals("x\n", Files.readString(dir.resolve(H2Maintenance.GRAPH_DIR).resolve("4/notes..jsonl")));
    }

    private static final DateTimeFormatter TRACE_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSXXX");

    /** The note ids in the live data file and in each one kept beside it, read from copies. */
    private Map<String, List<Long>> noteIdsByDataFile(Path dir) throws Exception {
        var found = new HashMap<String, List<Long>>();
        for (var name : names(dir)) {
            if (!name.startsWith(H2Maintenance.DATA_FILE)) continue;
            var look = Files.createDirectories(tmp.resolve("look-" + name));
            Files.copy(dir.resolve(name), look.resolve(H2Maintenance.DATA_FILE));
            var ids = new ArrayList<Long>();
            try (var c = open(look); var s = c.createStatement(); var rs = s.executeQuery("SELECT id FROM note ORDER BY id")) {
                while (rs.next()) ids.add(rs.getLong(1));
            }
            found.put(name, ids);
        }
        return found;
    }

    private static void addNote(Path dir, long id) throws SQLException {
        try (var c = open(dir); var s = c.createStatement()) {
            s.execute("INSERT INTO note VALUES(" + id + ", 'added')");
        }
    }

    @Test
    void aSecondRestoreKeepsWhatTheFirstOneSetAside() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 2);
        graphFile(dir, "4/term.jsonl", "backup A\n");
        var a = tmp.resolve("a.zip");
        H2Maintenance.backupOffline(dir, a);
        addNote(dir, 901);
        graphFile(dir, "4/term.jsonl", "backup B\n");
        var b = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, b);
        addNote(dir, 902);
        graphFile(dir, "4/term.jsonl", "in neither backup\n");

        H2Maintenance.restore(a, dir, "20260909T100000Z");
        H2Maintenance.restore(b, dir, "20260909T100500Z");

        assertEquals(Map.of("jclaw.mv.db", List.of(0L, 1L, 901L),
                        "jclaw.mv.db.pre-restore-20260909T100000Z", List.of(0L, 1L, 901L, 902L),
                        "jclaw.mv.db.pre-restore-20260909T100500Z", List.of(0L, 1L)), noteIdsByDataFile(dir),
                "backup B is live, the first copy still holds the row in neither backup, and the second is backup A");
        assertEquals("in neither backup\n", Files.readString(dir.resolve("memory-graph.pre-restore-20260909T100000Z/4/term.jsonl")));
        assertEquals("backup A\n", Files.readString(dir.resolve("memory-graph.pre-restore-20260909T100500Z/4/term.jsonl")));
        assertEquals("backup B\n", Files.readString(dir.resolve("memory-graph/4/term.jsonl")));
    }

    @Test
    void aRestoreRefusesToReplaceACopyAlreadySetAsideAndChangesNothing() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 2);
        graphFile(dir, "4/term.jsonl", "live\n");
        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);
        H2Maintenance.restore(zip, dir, RESTORED_AT);
        addNote(dir, 901);
        Files.writeString(dir.resolve(H2Maintenance.TRACE_FILE), "a trace\n");
        var beforeNames = names(dir);
        var live = H2Maintenance.sha256(dataFile(dir));
        var kept = H2Maintenance.sha256(dir.resolve(PRE_RESTORE_DB));

        var refused = assertThrows(IOException.class, () -> H2Maintenance.restore(zip, dir, RESTORED_AT));

        assertEquals(PRE_RESTORE_GRAPH + " is already there; nothing was moved", refused.getMessage());
        assertEquals(beforeNames, names(dir), "nothing moved, and no scratch file left");
        assertEquals(live, H2Maintenance.sha256(dataFile(dir)));
        assertEquals(kept, H2Maintenance.sha256(dir.resolve(PRE_RESTORE_DB)));
    }

    /** What the panel says from {@code dir}'s trace, with a database that answers. */
    private static DatabaseHealth.Assessment healthOf(Path dir, Instant now) throws Exception {
        var events = DatabaseHealth.corruptionEvents(dir.resolve(H2Maintenance.TRACE_FILE));
        return DatabaseHealth.assess(DatabaseHealth.summarize(events, now), 1L, null);
    }

    private void aRestoreOverADamagedDatabaseReadsHealthy(ZoneOffset hostZone, String stampedWith) throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 2);
        var zip = tmp.resolve("b.zip");
        H2Maintenance.backupOffline(dir, zip);
        var now = Instant.parse("2026-09-09T10:00:00Z");
        var stamp = TRACE_STAMP.format(now.minus(1, ChronoUnit.HOURS).atOffset(hostZone));
        assertTrue(stamp.endsWith(stampedWith), stamp);
        var trace = stamp + " jdbc[3]: exception\n"
                + "org.h2.jdbc.JdbcSQLNonTransientException: File corrupted while reading record: \"null\" [90030-260]\n"
                + stamp + " jdbc[4]: exception\n"
                + "org.h2.jdbc.JdbcSQLDataException: Value too long for column \"TOKEN\": %s [22001-260]\n";
        Files.writeString(dir.resolve(H2Maintenance.TRACE_FILE), trace.formatted("'a rejected token'"));
        assertEquals(DatabaseHealth.Verdict.ATTENTION, healthOf(dir, now).verdict(), "the replaced database was going bad");

        H2Maintenance.restore(zip, dir, RESTORED_AT);

        var health = healthOf(dir, now);
        assertEquals(DatabaseHealth.Verdict.HEALTHY, health.verdict(), health.reason());
        assertEquals(List.of("credential-encryption.json", "jclaw.mv.db", PRE_RESTORE_DB, "jclaw.trace.db.pre-restore-" + RESTORED_AT,
                "memory-graph"), names(dir));
        assertEquals(trace.formatted("'" + "*".repeat("a rejected token".length()) + "'"),
                Files.readString(dir.resolve("jclaw.trace.db.pre-restore-" + RESTORED_AT)));
    }

    @Test
    void aRestoreSetsTheOldTraceAsideMaskedOnAHostWithAnOffset() throws Exception {
        aRestoreOverADamagedDatabaseReadsHealthy(ZoneOffset.ofHours(8), "+08:00");
    }

    @Test
    void aRestoreSetsTheOldTraceAsideMaskedOnAHostSetToUtc() throws Exception {
        aRestoreOverADamagedDatabaseReadsHealthy(ZoneOffset.UTC, "Z");
    }

    // ---- repair ----

    @Test
    void repairRebuildsWithEnumLabelsAndKeepsTheIntermediatesAside() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 40);

        var m = H2Maintenance.repair(dir, "20260909T120000Z");

        assertTrue(m.ok(), m.summary());
        assertTrue(m.referenceAvailable());
        assertEquals(0, m.unrecoveredRows());
        assertEquals(0, m.scriptErrors());
        assertTrue(m.failures().isEmpty(), () -> "failures: " + m.failures());
        var note = m.tables().stream().filter(t -> t.name().equals("PUBLIC.NOTE")).findFirst().orElseThrow();
        assertEquals(Long.valueOf(40), note.expected());
        assertEquals(40, note.staged());
        assertEquals(40, note.restored());

        // Recover stages ENUM values as ordinals even from an intact file, in an INTEGER column that the copy turns
        // back into labels itself.
        assertEquals(List.of("WRITING", "OTHER", "CODING"), categories(dir));
        assertEquals(40, count(dir, "note"));

        // What the repair created is listed with a checksum that matches the file on disk.
        var listed = m.files().stream().map(H2Maintenance.FileEntry::name).toList();
        assertEquals(List.of("jclaw.mv.db.damaged-20260909T120000Z", "jclaw.h2.sql.20260909T120000Z",
                "jclaw.mv.txt.20260909T120000Z"), listed);
        for (var f : m.files()) {
            assertEquals(f.sha256(), H2Maintenance.sha256(dir.resolve(f.name())), f.name());
            assertEquals(f.bytes(), Files.size(dir.resolve(f.name())), f.name());
        }
        assertTrue(m.intermediateBytes() > 0);

        var manifest = H2Maintenance.latestManifest(dir);
        assertNotNull(manifest);
        assertEquals(m.stamp(), manifest.stamp());
        assertEquals(m.files(), manifest.files());
        assertTrue(Files.exists(dir.resolve("repair-20260909T120000Z.json")));
        assertFalse(Files.exists(dir.resolve(H2Maintenance.LOCK_FILE)));
    }

    @Test
    void aTableShortOfItsReferenceCountIsNamedAndTheRepairIsNotCalledSuccessful() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 40);
        // The reference is what the damaged file reported before the repair; here it claims one row
        // more than Recover can stage, which is exactly what a rolled-back page looks like from outside.
        var reference = new H2Maintenance.Reference(Map.of("PUBLIC.NOTE", 41L, "PUBLIC.PROMPT", 3L), null);

        var m = H2Maintenance.repair(dir, "20260909T121500Z", reference);

        assertFalse(m.ok());
        var note = m.tables().stream().filter(t -> t.name().equals("PUBLIC.NOTE")).findFirst().orElseThrow();
        assertEquals(Long.valueOf(41), note.expected());
        assertEquals(40, note.restored());
        assertFalse(note.matches());
        assertTrue(m.summary().contains("1 table short: PUBLIC.NOTE 40 of 41"), m.summary());
        var prompt = m.tables().stream().filter(t -> t.name().equals("PUBLIC.PROMPT")).findFirst().orElseThrow();
        assertTrue(prompt.matches());
    }

    @Test
    void referenceCountsReadTheFileAsItIsOrSayWhyNot() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 7);
        var ref = H2Maintenance.referenceCounts(dir);
        assertNull(ref.error());
        assertEquals(Long.valueOf(7), ref.counts().get("PUBLIC.NOTE"));
        assertEquals(Long.valueOf(3), ref.counts().get("PUBLIC.PROMPT"));
        assertFalse(Files.exists(dir.resolve(H2Maintenance.LOCK_FILE)), "a read-only look leaves no lock behind");

        var broken = Files.createDirectories(tmp.resolve("broken"));
        buildDatabase(broken, 7);
        zero(dataFile(broken), 2, 4);
        var none = H2Maintenance.referenceCounts(broken);
        assertNotNull(none.error());
        assertTrue(none.error().startsWith("the damaged file would not open"), none.error());
    }

    @Test
    void repairOfADamagedFileKeepsItsReportConsistentWithTheRebuiltDatabase() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, NOTES);
        var file = dataFile(dir);
        var blocks = Files.size(file) / BLOCK;
        zero(file, blocks - 1, blocks);

        var m = H2Maintenance.repair(dir, "20260909T123000Z");

        // Which rows a zeroed block costs depends on MVStore's layout, which follows the JVM's processor
        // count: at six or fewer the block takes the schema with it and the rebuild creates no tables.
        // So this pins the invariants that must hold whatever it cost: every figure in the report is the
        // rebuilt file's truth, and "ok" is claimed only when every table reached its reference count.
        for (var t : m.tables()) {
            assertEquals(t.restored(), rowsOrNone(dir, t.name().substring("PUBLIC.".length())), t.name());
            assertTrue(t.staged() >= t.restored(), t.name());
        }
        assertEquals(m.tables().stream().allMatch(H2Maintenance.TableResult::matches)
                && m.failures().isEmpty() && m.scriptErrors() == 0, m.ok(), m.summary());
        if (m.tables().stream().anyMatch(t -> t.name().equals("PUBLIC.PROMPT") && t.restored() > 0)) {
            assertEquals(List.of("WRITING", "OTHER", "CODING"), categories(dir));
        }
        assertTrue(Files.exists(dir.resolve(H2Maintenance.DATA_FILE + ".damaged-20260909T123000Z")));
    }

    @Test
    void aFileRecoverCannotReadIsReportedIncompleteNotRepaired() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 200);
        // The first chunk: with it gone Recover cannot assemble a valid chunk set at all.
        zero(dataFile(dir), 2, 4);

        var m = H2Maintenance.repair(dir, "20260909T130000Z");

        assertFalse(m.ok());
        assertFalse(m.referenceAvailable(), "a file that will not open has no reference to offer");
        assertTrue(m.tables().isEmpty(), () -> "tables: " + m.tables());
        assertTrue(m.scriptErrors() >= 1, "Recover marks the page it could not read");
        assertTrue(m.summary().startsWith("nothing recovered"), m.summary());
        assertTrue(Files.exists(dir.resolve(H2Maintenance.DATA_FILE + ".damaged-20260909T130000Z")),
                "the damaged file is kept aside — it is the only route to another attempt");
    }

    // ---- cleanup ----

    @Test
    void cleanDeletesExactlyTheManifestFilesAndRefusesATamperedOne() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 300);
        // An undamaged file: the cleanup is gated on a successful repair, so make one deterministically.
        var m = H2Maintenance.repair(dir, "20260909T140000Z");
        assertTrue(m.ok(), m.summary());
        assertTrue(m.referenceAvailable());
        assertEquals(300, count(dir, "note"));

        // Bystanders the cleanup must never touch.
        Files.createDirectories(dir.resolve("backups"));
        Files.writeString(dir.resolve("backups").resolve("jclaw-20260901T000000Z.zip"), "zip");
        Files.writeString(dir.resolve("unrelated.txt"), "keep me");
        var liveSha = H2Maintenance.sha256(dataFile(dir));

        // Tamper with one intermediate: the cleanup refuses outright and deletes nothing.
        var dump = dir.resolve("jclaw.mv.txt.20260909T140000Z");
        var original = Files.readAllBytes(dump);
        Files.write(dump, "x".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        var refused = H2Maintenance.clean(dir, m, false);
        assertFalse(refused.ok());
        assertEquals("jclaw.mv.txt.20260909T140000Z has changed since the repair wrote it (checksum differs)", refused.reason());
        for (var f : m.files()) {
            assertTrue(Files.exists(dir.resolve(f.name())), f.name() + " must survive a refused cleanup");
        }
        assertTrue(Files.exists(dir.resolve("repair-20260909T140000Z.json")));

        Files.write(dump, original);
        var dry = H2Maintenance.clean(dir, m, true);
        assertTrue(dry.ok());
        assertEquals(m.files().size(), dry.deleted().size());
        assertTrue(Files.exists(dump), "a dry run deletes nothing");

        var done = H2Maintenance.clean(dir, m, false);
        assertTrue(done.ok());
        assertEquals(m.intermediateBytes(), done.reclaimedBytes());
        for (var f : m.files()) {
            assertFalse(Files.exists(dir.resolve(f.name())), f.name() + " should be gone");
        }
        assertFalse(Files.exists(dir.resolve("repair-20260909T140000Z.json")), "the manifest goes last");
        assertNull(H2Maintenance.latestManifest(dir));
        assertEquals(liveSha, H2Maintenance.sha256(dataFile(dir)), "the live file is untouched");
        assertTrue(Files.exists(dir.resolve("backups").resolve("jclaw-20260901T000000Z.zip")));
        assertTrue(Files.exists(dir.resolve("unrelated.txt")));
    }

    /** Each of {@code m}'s files as it is on disk now, or null where one is gone. */
    private static Map<String, String> onDisk(Path dir, H2Maintenance.Manifest m) throws Exception {
        var found = new HashMap<String, String>();
        for (var f : m.files()) {
            var path = dir.resolve(f.name());
            found.put(f.name(), Files.exists(path) ? H2Maintenance.sha256(path) : null);
        }
        return found;
    }

    private static Map<String, String> recorded(H2Maintenance.Manifest m) {
        return m.files().stream().collect(Collectors.toUnmodifiableMap(H2Maintenance.FileEntry::name, H2Maintenance.FileEntry::sha256));
    }

    @Test
    void twoSuccessfulRepairsAreEachCleanedUpNewestFirst() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 20);
        Files.writeString(dir.resolve(H2Maintenance.TRACE_FILE), "the first damage\n");
        var first = H2Maintenance.repair(dir, "20260909T140000Z");
        assertTrue(first.ok(), first.summary());
        addNote(dir, 901);
        var second = H2Maintenance.repair(dir, "20260909T150000Z");
        assertTrue(second.ok(), second.summary());

        for (var expected : List.of(second, first)) {
            var latest = H2Maintenance.latestManifest(dir);
            assertEquals(expected.stamp(), latest.stamp());
            var done = H2Maintenance.clean(dir, latest, false);
            assertEquals("", done.reason());
            assertTrue(done.ok());
            assertEquals(expected.files(), done.deleted());
        }
        assertEquals(List.of(H2Maintenance.DATA_FILE), names(dir), "no file of either repair is left");
        assertEquals(21, count(dir, "note"));
    }

    @Test
    void cleaningASuccessfulRepairLeavesAnEarlierIncompleteOneWhole() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 20);
        var incomplete = H2Maintenance.repair(dir, "20260909T140000Z",
                new H2Maintenance.Reference(Map.of("PUBLIC.NOTE", 21L, "PUBLIC.PROMPT", 3L), null));
        assertFalse(incomplete.ok(), "one row short");
        var successful = H2Maintenance.repair(dir, "20260909T150000Z");
        assertTrue(successful.ok(), successful.summary());

        assertTrue(H2Maintenance.clean(dir, successful, false).ok());

        assertEquals(recorded(incomplete), onDisk(dir, incomplete), "they can hold the only copy of the missing row");
        assertEquals(List.of("jclaw.h2.sql.20260909T140000Z", "jclaw.mv.db", "jclaw.mv.db.damaged-20260909T140000Z",
                "jclaw.mv.txt.20260909T140000Z", "repair-20260909T140000Z.json"), names(dir));
        var refused = H2Maintenance.clean(dir, H2Maintenance.latestManifest(dir), false);
        assertEquals("the repair on 20260909T140000Z did not recover everything (" + incomplete.summary()
                + "); the damaged file is kept for another attempt", refused.reason());
    }

    @Test
    void aRepairRefusesToReplaceFilesAlreadyKeptUnderItsStamp() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var first = H2Maintenance.repair(dir, "20260909T140000Z");
        var live = H2Maintenance.sha256(dataFile(dir));

        var refused = assertThrows(IOException.class, () -> H2Maintenance.repair(dir, "20260909T140000Z"));

        assertEquals("jclaw.h2.sql.20260909T140000Z is already there; nothing was moved", refused.getMessage());
        assertEquals(recorded(first), onDisk(dir, first));
        assertEquals(live, H2Maintenance.sha256(dataFile(dir)));
    }

    /** Rewrite {@code m} as a repair up to 1.2.5 left it: Recover's files under their own names, listed when {@code listed}. */
    private static H2Maintenance.Manifest asAnEarlierReleaseLeftIt(Path dir, H2Maintenance.Manifest m, boolean listed) throws Exception {
        var files = new ArrayList<H2Maintenance.FileEntry>();
        for (var f : m.files()) {
            var fixed = f.name().replace("." + m.stamp(), "");
            if (!fixed.equals(f.name())) {
                Files.move(dir.resolve(f.name()), dir.resolve(fixed), StandardCopyOption.REPLACE_EXISTING);
                if (listed) files.add(new H2Maintenance.FileEntry(fixed, f.bytes(), f.sha256()));
            } else {
                files.add(f);
            }
        }
        var earlier = new H2Maintenance.Manifest(m.stamp(), m.ok(), m.summary(), m.damagedFile(), m.damagedTrace(), files, m.tables(),
                m.referenceAvailable(), m.referenceError(), m.unrecoveredRows(), m.scriptErrors(), m.failures(), m.restoredBytes());
        Files.writeString(dir.resolve("repair-" + m.stamp() + ".json"), new Gson().toJson(earlier));
        return earlier;
    }

    @Test
    void aRepairKeepsTheFilesAnEarlierReleasesRepairLeftUnderRecoversOwnNames() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var earlier = asAnEarlierReleaseLeftIt(dir, H2Maintenance.repair(dir, "20260909T140000Z"), true);
        assertEquals(List.of("jclaw.mv.db.damaged-20260909T140000Z", "jclaw.h2.sql", "jclaw.mv.txt"),
                earlier.files().stream().map(H2Maintenance.FileEntry::name).toList());
        addNote(dir, 901);

        var now = H2Maintenance.repair(dir, "20260909T150000Z");

        assertEquals(recorded(earlier), onDisk(dir, earlier));
        assertEquals(recorded(now), onDisk(dir, now));
        assertTrue(H2Maintenance.clean(dir, H2Maintenance.latestManifest(dir), false).ok());
        assertTrue(H2Maintenance.clean(dir, H2Maintenance.latestManifest(dir), false).ok());
        assertEquals(List.of(H2Maintenance.DATA_FILE), names(dir));
    }

    @Test
    void aRepairAfterOneCutShortPutsTheEarlierFilesBack() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var earlier = asAnEarlierReleaseLeftIt(dir, H2Maintenance.repair(dir, "20260909T140000Z"), true);
        // Killed while Recover ran: the earlier files are still out of its way, and its own are half written.
        for (var name : List.of("jclaw.h2.sql", "jclaw.mv.txt")) {
            Files.move(dir.resolve(name), dir.resolve(name + ".held"));
            Files.writeString(dir.resolve(name), "half a dump");
        }

        H2Maintenance.repair(dir, "20260909T150000Z");

        assertEquals(recorded(earlier), onDisk(dir, earlier));
        assertFalse(names(dir).stream().anyMatch(n -> n.endsWith(".held")), names(dir).toString());
    }

    @Test
    void twoRepairsOfAnEarlierReleaseAreBothCleanedUpThoughTheSecondWroteOverTheFirst() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var first = asAnEarlierReleaseLeftIt(dir, H2Maintenance.repair(dir, "20260909T140000Z"), true);
        addNote(dir, 901);
        Files.move(dir.resolve("jclaw.h2.sql"), tmp.resolve("first.sql"));
        Files.move(dir.resolve("jclaw.mv.txt"), tmp.resolve("first.txt"));
        var second = asAnEarlierReleaseLeftIt(dir, H2Maintenance.repair(dir, "20260909T150000Z"), false);
        assertEquals(List.of("jclaw.mv.db.damaged-20260909T150000Z"), second.files().stream().map(H2Maintenance.FileEntry::name).toList());
        assertNotEquals(recorded(first), onDisk(dir, first), "the first manifest's checksums no longer match");

        var newest = H2Maintenance.clean(dir, H2Maintenance.latestManifest(dir), false);
        assertEquals(List.of("jclaw.mv.db.damaged-20260909T150000Z", "jclaw.h2.sql", "jclaw.mv.txt"),
                newest.deleted().stream().map(H2Maintenance.FileEntry::name).toList());
        var oldest = H2Maintenance.clean(dir, H2Maintenance.latestManifest(dir), false);

        assertEquals("", oldest.reason());
        assertEquals(List.of(H2Maintenance.DATA_FILE), names(dir));
    }

    @Test
    void cleanRefusesTheManifestOfAnIncompleteRepair() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var incomplete = new H2Maintenance.Manifest("s", false, "1 table short: PUBLIC.NOTE 0 of 5", "x", null,
                List.of(new H2Maintenance.FileEntry("jclaw.h2.sql", 1, "00")),
                List.of(), true, null, 0, 0, List.of(), 0);
        Files.writeString(dir.resolve("jclaw.h2.sql"), "-- kept");
        var result = H2Maintenance.clean(dir, incomplete, false);
        assertFalse(result.ok());
        assertTrue(result.reason().contains("did not recover everything"), result.reason());
        assertTrue(Files.exists(dir.resolve("jclaw.h2.sql")), "nothing is deleted from an incomplete repair");
    }

    @Test
    void cleanRefusesAManifestNamingTheLiveFile() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 5);
        var hostile = new H2Maintenance.Manifest("s", true, "", "x", null,
                List.of(new H2Maintenance.FileEntry(H2Maintenance.DATA_FILE, 1, "00")),
                List.of(), true, null, 0, 0, List.of(), 0);
        var result = H2Maintenance.clean(dir, hostile, false);
        assertFalse(result.ok());
        assertTrue(Files.exists(dataFile(dir)));
        var traversal = new H2Maintenance.Manifest("s", true, "", "x", null,
                List.of(new H2Maintenance.FileEntry("../escape", 1, "00")),
                List.of(), true, null, 0, 0, List.of(), 0);
        assertFalse(H2Maintenance.clean(dir, traversal, false).ok());
        for (var name : List.of("jclaw.mv.db.pre-restore", "memory-graph.pre-restore", PRE_RESTORE_DB, PRE_RESTORE_GRAPH,
                "jclaw.trace.db.pre-restore-" + RESTORED_AT)) {
            var kept = Files.writeString(dir.resolve(name), "kept by a restore");
            var naming = new H2Maintenance.Manifest("s", true, "", "x", null,
                    List.of(new H2Maintenance.FileEntry(name, Files.size(kept), H2Maintenance.sha256(kept))),
                    List.of(), true, null, 0, 0, List.of(), 0);
            assertEquals("refusing to delete " + name, H2Maintenance.clean(dir, naming, false).reason());
            assertTrue(Files.exists(kept), name);
        }
    }

    // ---- the command line jclaw.sh drives ----

    @Test
    void theCommandLineReportsAndExitsLikeATool() throws Exception {
        var out = new ByteArrayOutputStream();
        var print = new PrintStream(out, true, StandardCharsets.UTF_8);

        assertEquals(1, H2Maintenance.run(new String[0], print));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("usage:"));

        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 3);
        var zip = tmp.resolve("cli.zip");
        out.reset();
        assertEquals(0, H2Maintenance.run(new String[]{"backup", dir.toString(), zip.toString()}, print));
        assertTrue(Files.exists(zip));
        assertEquals(0, H2Maintenance.run(new String[]{"validate", zip.toString()}, print));

        out.reset();
        Files.writeString(tmp.resolve("bad.zip"), "nope");
        assertEquals(1, H2Maintenance.run(new String[]{"validate", tmp.resolve("bad.zip").toString()}, print));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("invalid: not a zip archive"));

        out.reset();
        assertEquals(0, H2Maintenance.run(new String[]{"list", tmp.toString()}, print));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("cli.zip"));

        out.reset();
        assertEquals(0, H2Maintenance.run(new String[]{"status", dir.toString()}, print));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("repair remnants: none"));

        assertEquals(1, H2Maintenance.run(new String[]{"restore"}, print), "a missing argument is a usage error");
        var before = names(dir);
        assertEquals(1, H2Maintenance.run(new String[]{"restore", dir.toString(), zip.toString()}, print), "so is a missing stamp");
        assertEquals(before, names(dir));

        Files.writeString(dir.resolve("jclaw.mv.db.pre-restore"), "x".repeat(1000));
        Files.writeString(Files.createDirectories(dir.resolve("memory-graph.pre-restore/4")).resolve("term.jsonl"), "x".repeat(24));
        Files.writeString(dir.resolve("jclaw.trace.db.pre-restore-" + RESTORED_AT), "x".repeat(1024));
        out.reset();
        assertEquals(0, H2Maintenance.run(new String[]{"status", dir.toString()}, print));
        assertEquals("pre-restore copies: 2.0 KB (kept until the next backup)",
                out.toString(StandardCharsets.UTF_8).lines().filter(l -> l.contains("pre-restore")).collect(Collectors.joining("\n")));
    }

    // ---- compaction of the old credential copies (JCLAW-1455) ----

    private static String stamp(Instant at) {
        return at.truncatedTo(ChronoUnit.SECONDS).toString().replace("-", "").replace(":", "");
    }

    @Test
    void compactRewritesTheFileRowForRowAndRecordsIt() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 50);
        CredentialCopies.NONE.afterPass(2, 0, Instant.parse("2026-10-16T01:00:00Z")).write(dir);
        // What an interrupted run leaves: the copy, never the data file, which is only ever replaced whole.
        Files.writeString(dir.resolve("jclaw-compacting.mv.db"), "half a copy");

        var out = new ByteArrayOutputStream();
        var print = new PrintStream(out, true, StandardCharsets.UTF_8);
        assertEquals(0, H2Maintenance.run(new String[]{"status", dir.toString()}, print));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("still holds their old plaintext"), out.toString(StandardCharsets.UTF_8));

        out.reset();
        assertEquals(0, H2Maintenance.run(new String[]{"compact", dir.toString(), "20261016T030000Z"}, print),
                out.toString(StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("tables checked row for row"), out.toString(StandardCharsets.UTF_8));
        assertEquals(50, count(dir, "note"));
        assertEquals(List.of("WRITING", "OTHER", "CODING"), categories(dir));
        assertFalse(names(dir).stream().anyMatch(n -> n.startsWith("jclaw-compacting")), names(dir).toString());

        var copies = CredentialCopies.read(dir);
        assertNull(copies.due());
        assertEquals("2026-10-16T03:00:00Z", copies.compactedAt());

        out.reset();
        assertEquals(1, H2Maintenance.run(new String[]{"compact", dir.toString(), "yesterday"}, print),
                "a stamp that is not one is a usage error, before anything is touched");
        assertEquals(2, H2Maintenance.run(new String[]{"compact", tmp.resolve("empty").toString(), "20261016T030000Z"}, print),
                "no database to compact");
    }

    @Test
    void restoringABackupTakenWhileTheFileHeldPlaintextBringsBackNoOldCopies() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("d"));
        buildDatabase(dir, 3);
        var zip = tmp.resolve("held-plaintext.zip");
        try (var c = open(dir)) {
            H2Maintenance.backupOnline(c, zip);
        }
        var now = Instant.now();
        CredentialCopies.NONE.afterPass(1, 0, now.minus(1, ChronoUnit.HOURS)).afterCompaction(now.plus(1, ChronoUnit.HOURS)).write(dir);

        var out = new ByteArrayOutputStream();
        var print = new PrintStream(out, true, StandardCharsets.UTF_8);
        assertEquals(0, H2Maintenance.run(new String[]{"list", tmp.toString(), dir.toString()}, print));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("held-plaintext.zip") 
                && out.toString(StandardCharsets.UTF_8).contains("(credentials unencrypted)"), out.toString(StandardCharsets.UTF_8));

        assertNull(CredentialCopies.read(dir).due());
        var before = H2Maintenance.sha256(dataFile(dir));
        assertEquals(1, H2Maintenance.run(new String[]{"restore", dir.toString(), zip.toString(), "yesterday"}, print));
        assertEquals(before, H2Maintenance.sha256(dataFile(dir)), "a stamp that is not one refuses before the swap");
        var restoredAt = now.plus(2, ChronoUnit.HOURS);
        assertEquals(0, H2Maintenance.run(new String[]{"restore", dir.toString(), zip.toString(), stamp(restoredAt)}, print));
        var copies = CredentialCopies.read(dir);
        assertNull(copies.due(), "the restore rewrote the file with its live rows alone, so the backup's free pages stayed behind");
        assertEquals(restoredAt.truncatedTo(ChronoUnit.SECONDS).toString(), copies.compactedAt());
        assertEquals(3, count(dir, "note"));
    }

    // ---- the standalone guarantee jclaw.sh relies on ----

    @Test
    void theEngineStandsAlone() {
        // jclaw.sh runs this class with the app stopped, on a classpath of the H2 and Gson jars
        // from the framework lib plus the compiled classes — nothing from the app's dependency
        // tree, and nothing from Play. A reference outside that set fails at runtime with the
        // database down, which is the worst moment to learn about it.
        ArchRule rule = classes().that().haveNameMatching("services\\.database\\.(H2Maintenance|CredentialCopies|H2TraceMask)(\\$.*)?")
                .should().onlyDependOnClassesThat()
                .resideInAnyPackage("java..", "org.h2..", "com.google.gson..", "org.jspecify..", "services.database")
                .because("jclaw.sh runs H2Maintenance out of process on the H2 and Gson jars alone (JCLAW-1165): "
                        + "keep these classes on the JDK, H2, Gson and services.database, and move anything else "
                        + "they need into services.database or out to a caller jclaw.sh does not run");
        rule.check(ArchitectureTest.APP_CLASSES);
    }

    /** A short table reads against its reference count, or against its staged rows when no reference was read. */
    @Test
    void theRepairReportCountsAShortTableAgainstItsReferenceOrElseItsStagedRows() throws Exception {
        var manifest = new H2Maintenance.Manifest("20261224-000000", false, "2 of 3 tables short", "jclaw.mv.db", null,
                List.of(), List.of(
                        new H2Maintenance.TableResult("AGENT", 5L, 5, 5),
                        new H2Maintenance.TableResult("MESSAGE", 10L, 9, 7),
                        new H2Maintenance.TableResult("EVENT_LOG", null, 9, 7)),
                true, null, 0, 0, List.of(), 0);
        var printReport = H2Maintenance.class.getDeclaredMethod("printReport", H2Maintenance.Manifest.class,
                PrintStream.class);
        printReport.setAccessible(true);
        var out = new ByteArrayOutputStream();

        printReport.invoke(null, manifest, new PrintStream(out, true, StandardCharsets.UTF_8));

        assertEquals(List.of("repair incomplete: 2 of 3 tables short",
                        "  ok    AGENT  5 rows",
                        "  SHORT MESSAGE  7 of 10 rows",
                        "  SHORT EVENT_LOG  7 of 9 rows"),
                out.toString(StandardCharsets.UTF_8).lines().limit(4).toList());
    }
}
