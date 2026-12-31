package services.database;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import memory.graph.GraphStore;
import org.h2.engine.Constants;
import org.hibernate.JDBCException;
import org.hibernate.Session;
import org.jspecify.annotations.Nullable;
import play.Play;
import play.db.jpa.JPA;
import services.ConfigService;
import services.EventLogger;
import services.RestartService;
import services.TimezoneResolver;
import services.Tx;
import utils.AppClock;
import utils.DbPoolStats;
import utils.OwnFolders;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The application side of database maintenance (JCLAW-1165): the health strip, online
 * backups with retention, the cleanup gate, and the handoff of restore and repair to
 * {@code jclaw.sh} — both need the database closed, and this JVM is the one holding it open.
 */
public final class DatabaseService {

    public static final String CATEGORY = "database";
    public static final String KEY_DIR = "db.backup.dir";
    public static final String KEY_RETENTION = "db.backup.retention";
    public static final String KEY_SCHEDULE = "db.backup.schedule";
    public static final int DEFAULT_RETENTION = 7;
    /** Written by {@code jclaw.sh} across a restore or repair; mirrors {@code upgrade-status.json}. */
    static final String STATUS_FILE = "logs/database-status.json";
    static final String BACKUP_PREFIX = "jclaw-";
    static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    // A zip, or one of the raw .mv.db copies jclaw.sh upgrade takes; only a zip restores.
    private static final Pattern BACKUP_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*\\.(zip|mv\\.db)");
    private static final String UPGRADE_COPY_SUFFIX = ".mv.db";
    private static final Pattern SCHEDULE = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");

    /** Test seams: the live directories are the running install's, which no test may touch. */
    public static @Nullable Path dataDirForTest;
    public static @Nullable Path backupsDirForTest;
    /** Test seam: replaces the {@code SELECT 1} probe. */
    public static @Nullable ProbeForTest probeForTest;
    private static volatile boolean probeFailsInDatabaseForTest;
    /** Test seam: replaces H2's {@code BACKUP TO}, which the in-memory test database refuses; it writes the zip. */
    @SuppressWarnings("java:S3077") // a test seam swapped whole, never changed in place
    private static volatile @Nullable OnlineCopyForTest onlineCopyOverride;

    /**
     * Test seam: whether the real probe, which {@link #probeForTest} replaces, fails inside the database ahead of its
     * query, as when the database cannot answer. Process-wide, so it reaches a probe run on a thread of its own.
     */
    public static void failProbeInDatabaseForTest(boolean fail) {
        probeFailsInDatabaseForTest = fail;
    }

    /** Replaces the online copy with {@code seam}, or restores H2's {@code BACKUP TO} when it is null. */
    public static void setOnlineCopyForTest(@Nullable OnlineCopyForTest seam) {
        onlineCopyOverride = seam;
    }

    @FunctionalInterface
    public interface ProbeForTest {
        @Nullable String error();
    }

    @FunctionalInterface
    public interface OnlineCopyForTest {
        void copy(Path zip) throws IOException;
    }

    private static volatile @Nullable LocalDate lastScheduledRun;
    private static volatile @Nullable String lastScheduledError;
    private static volatile @Nullable Instant lastScheduledAt;

    /**
     * @param unencrypted taken while the data file held credential plaintext, so the backup holds it too
     * @param check       the write check (JF-311): FAILED for a backup whose name says so; for the backup just taken,
     *                    what the check found; otherwise null, since a pass leaves no mark to read back
     * @param checkDetail what the check saw, for the backup just taken
     */
    public record BackupInfo(String id, long bytes, String createdAt, boolean unencrypted,
                             H2Maintenance.@Nullable Outcome check, @Nullable String checkDetail) {
        public BackupInfo(String id, long bytes, String createdAt) {
            this(id, bytes, createdAt, false, null, null);
        }

        static BackupInfo listed(String id, long bytes, String createdAt, boolean unencrypted) {
            return new BackupInfo(id, bytes, createdAt, unencrypted,
                    H2Maintenance.checkFailed(id) ? H2Maintenance.Outcome.FAILED : null, null);
        }
    }

    /**
     * What a compaction would remove from the data file now ({@code PLAINTEXT} or {@code PREVIOUS_SECRET}), or null,
     * and when the credentials were first encrypted and the file last compacted (JCLAW-1455).
     */
    public record CredentialCopiesView(@Nullable String due, @Nullable String encryptedAt, @Nullable String compactedAt) {}

    /** The helper's progress across a restore or repair, or null when none has run. */
    public record LastOperation(@Nullable String op, @Nullable String phase, @Nullable String message,
                                @Nullable String startedAt, @Nullable String backup) {}

    public record Status(String verdict, String reason,
                         long dataFileBytes, long traceFileBytes, long preRestoreBytes, long intermediateBytes,
                         long freeBytes, String h2Version,
                         @Nullable Long probeMs, @Nullable DbPoolStats pool,
                         int corruption24h, int corruption7d, @Nullable String firstCorruptionAt,
                         @Nullable String lastBackupAt, @Nullable Long lastBackupAgeSeconds,
                         List<BackupInfo> backups, String backupsDir, int retention, @Nullable String schedule,
                         String timezone,
                         @Nullable String scheduledBackupAt, @Nullable String scheduledBackupError,
                         H2Maintenance.@Nullable Manifest repair,
                         boolean cleanupAvailable, @Nullable String cleanupUnavailableReason,
                         @Nullable LastOperation lastOperation,
                         boolean maintenanceAvailable, @Nullable String maintenanceUnavailableReason,
                         CredentialCopiesView credentials, List<BackupInfo> upgradeCopies,
                         @Nullable Long reclaimableBytes, int compactionFlagAtPercent, int compactionFlagAtMb,
                         boolean compactionFlagged) {}

    private DatabaseService() {}

    // ---- where things are ----

    public static Path dataDir() {
        var override = dataDirForTest;
        return override != null ? override : Play.applicationPath.toPath().resolve("data");
    }

    /** The backup folder, where {@link OwnFolders} found it. */
    public static Path backupsDir() {
        return OwnFolders.at(backupsDirAsNamed());
    }

    /** Normalized, as every sandbox names it ({@link services.WorkspaceFiles#workspaceRootAsNamed}). */
    public static Path backupsDirAsNamed() {
        var override = backupsDirForTest;
        if (override != null) {
            return override;
        }
        var configured = ConfigService.get(KEY_DIR);
        if (configured != null && !configured.isBlank()) {
            return Play.applicationPath.toPath().resolve(configured.trim()).normalize();
        }
        return dataDir().resolve("backups");
    }

    public static int retention() {
        return Math.max(1, ConfigService.getInt(KEY_RETENTION, DEFAULT_RETENTION));
    }

    public static @Nullable String schedule() {
        var s = ConfigService.get(KEY_SCHEDULE);
        return s == null || s.isBlank() ? null : s.trim();
    }

    // ---- config validation (called from ConfigService.setWithSideEffects) ----

    public static @Nullable String rejectionFor(String key, @Nullable String value) {
        var v = value == null ? "" : value.trim();
        return switch (key) {
            case KEY_RETENTION -> {
                try {
                    yield Integer.parseInt(v) >= 1 ? null : KEY_RETENTION + " must be at least 1.";
                } catch (NumberFormatException _) {
                    yield KEY_RETENTION + " must be a whole number of backups to keep.";
                }
            }
            case KEY_SCHEDULE -> v.isEmpty() || SCHEDULE.matcher(v).matches() ? null
                    : KEY_SCHEDULE + " must be a time of day as HH:mm (24-hour), or empty for no schedule.";
            case KEY_DIR -> v.isEmpty() ? KEY_DIR + " must be a directory path." : null;
            default -> null;
        };
    }

    // ---- backups ----

    /** A backup id is a bare file name inside a backups directory — never a path. */
    public static @Nullable Path resolveBackup(String id) {
        if (!BACKUP_ID.matcher(id).matches() || (id.endsWith(UPGRADE_COPY_SUFFIX) && !isUpgradeCopy(id))) {
            return null;
        }
        var dir = (isUpgradeCopy(id) ? upgradeCopiesDir() : backupsDir()).toAbsolutePath().normalize();
        var path = dir.resolve(id).toAbsolutePath().normalize();
        var parent = path.getParent();
        if (parent == null || !parent.equals(dir)) {
            return null;
        }
        return Files.isRegularFile(path) ? path : null;
    }

    public static List<BackupInfo> listBackups() {
        try {
            var copies = CredentialCopies.read(dataDir());
            var dir = backupsDir();
            var out = new ArrayList<BackupInfo>();
            for (var b : H2Maintenance.listBackups(dir)) {
                out.add(BackupInfo.listed(b.name(), b.bytes(), b.modified().toInstant().toString(),
                        copies.holdsPlaintext(CredentialCopies.takenAt(dir.resolve(b.name())))));
            }
            return out;
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Could not list backups in " + backupsDir(), e.getMessage());
            return List.of();
        }
    }

    // jclaw.sh upgrade names its copies jclaw-<version>-<stamp>.mv.db. The live jclaw.mv.db never matches, so a
    // db.backup.dir pointed at data/ cannot offer it for download or deletion.
    private static boolean isUpgradeCopy(String name) {
        return name.startsWith(BACKUP_PREFIX) && name.endsWith(UPGRADE_COPY_SUFFIX)
                && !name.equals(H2Maintenance.COMPACTING_DB + UPGRADE_COPY_SUFFIX);
    }

    /** Where {@code jclaw.sh upgrade} writes its copies: {@code data/backups}, whatever {@value #KEY_DIR} says. */
    static Path upgradeCopiesDir() {
        return dataDir().resolve("backups");
    }

    /** The raw data-file copies {@code jclaw.sh upgrade} keeps, newest first. */
    public static List<BackupInfo> listUpgradeCopies() {
        var dir = upgradeCopiesDir();
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        var copies = CredentialCopies.read(dataDir());
        try (var files = Files.list(dir)) {
            var out = new ArrayList<BackupInfo>();
            for (var p : files.filter(f -> isUpgradeCopy(f.getFileName().toString()) && Files.isRegularFile(f)).toList()) {
                var modified = Files.getLastModifiedTime(p).toInstant();
                out.add(BackupInfo.listed(p.getFileName().toString(), Files.size(p), modified.toString(),
                        copies.holdsPlaintext(modified)));
            }
            out.sort((a, b) -> b.createdAt().compareTo(a.createdAt()));
            return out;
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Could not list the upgrade copies in " + dir, e.getMessage());
            return List.of();
        }
    }

    /**
     * Online backup through the request's own connection: H2's {@code BACKUP TO} needs no downtime. Each copy then
     * takes the write check ({@link H2Maintenance#checkKeepsWrites}, JF-311); one that fails is taken again once, and
     * a second failure is kept, renamed to say so, because a restore through JClaw rewrites it whole. Unless the check
     * failed, every pre-restore copy has served its purpose and goes; the oldest backups beyond the retention count go
     * either way.
     *
     * @throws SQLException when H2 refuses — an in-memory database is not persistent, for one
     */
    public static BackupInfo backupNow() throws SQLException, IOException {
        var dir = Files.createDirectories(backupsDir());
        var zip = takeOnline(dir);
        var check = H2Maintenance.checkKeepsWrites(zip, dataDir());
        var detail = check.detail();
        if (check.outcome() == H2Maintenance.Outcome.FAILED) {
            EventLogger.warn(CATEGORY, "Backup " + zip.getFileName() + " failed the write check (" + check.detail()
                    + "); taking it again");
            Files.delete(zip);
            zip = takeOnline(dir);
            check = H2Maintenance.checkKeepsWrites(zip, dataDir());
            if (check.outcome() == H2Maintenance.Outcome.FAILED) {
                zip = H2Maintenance.markCheckFailed(zip);
                detail = check.detail() + ", on the first copy and again on a second";
            } else {
                detail = check.detail() + "; the first copy failed the check and was taken again";
            }
        }
        if (check.outcome() != H2Maintenance.Outcome.FAILED) {
            for (var copy : H2Maintenance.preRestoreCopies(dataDir())) {
                H2Maintenance.deleteTree(copy);
            }
        }
        prune(dir, retention());
        var line = "Database backed up to " + zip.getFileName() + " (" + H2Maintenance.human(Files.size(zip)) + "); " + detail;
        if (check.outcome() == H2Maintenance.Outcome.PASSED) {
            EventLogger.info(CATEGORY, line);
        } else {
            EventLogger.warn(CATEGORY, line);
        }
        return new BackupInfo(zip.getFileName().toString(), Files.size(zip), Files.getLastModifiedTime(zip).toInstant().toString(),
                CredentialCopies.read(dataDir()).holdsPlaintext(CredentialCopies.takenAt(zip)), check.outcome(), detail);
    }

    /** One online copy, database and graph, into {@code dir} under the current stamp. */
    private static Path takeOnline(Path dir) throws SQLException, IOException {
        var zip = dir.resolve(BACKUP_PREFIX + STAMP.format(AppClock.now()) + ".zip");
        // Graph writers wait across both steps, so no withdrawal lands between the database and the graph.
        try {
            GraphStore.get().pauseWriters(() -> {
                var seam = onlineCopyOverride;
                if (seam != null) {
                    seam.copy(zip);
                } else {
                    // doWork lends the session's connection; a JDBC refusal comes back wrapped, not as SQLException.
                    try {
                        JPA.em().unwrap(Session.class).doWork(connection -> H2Maintenance.backupOnline(connection, zip));
                    } catch (JDBCException e) {
                        throw e.getSQLException();
                    }
                }
                H2Maintenance.appendGraph(zip, dataDir());
                return null;
            });
        } catch (SQLException | IOException | RuntimeException e) {
            Files.deleteIfExists(zip);
            throw e;
        } catch (Exception e) {
            Files.deleteIfExists(zip);
            throw new IOException(e.getMessage(), e);
        }
        return zip;
    }

    /** Keep the newest {@code keep} of this service's own backups; uploads and upgrade copies are not counted. */
    public static void prune(Path dir, int keep) throws IOException {
        var ours = H2Maintenance.listBackups(dir).stream()
                .filter(b -> b.name().startsWith(BACKUP_PREFIX))
                .toList();
        for (var stale : ours.stream().skip(keep).toList()) {
            Files.deleteIfExists(dir.resolve(stale.name()));
        }
    }

    public static boolean deleteBackup(String id) throws IOException {
        var path = resolveBackup(id);
        if (path == null) {
            return false;
        }
        Files.delete(path);
        EventLogger.info(CATEGORY, "Deleted backup " + id);
        return true;
    }

    // ---- the scheduled backup ----

    /** True when {@code schedule} (HH:mm in the operator's zone) has arrived today and has not run today. */
    public static boolean isDue(@Nullable String schedule, ZonedDateTime now, @Nullable LocalDate lastRun) {
        if (schedule == null || !SCHEDULE.matcher(schedule).matches()) {
            return false;
        }
        var at = LocalTime.parse(schedule);
        var today = now.toLocalDate();
        return !today.equals(lastRun) && !now.toLocalTime().isBefore(at);
    }

    /**
     * The backup a fresh process should treat as today's scheduled run (JCLAW-1195): the newest
     * of this service's own backups when it was written today at or after {@code schedule};
     * otherwise null. The in-memory marker dies with the process, so without this every
     * restart after the scheduled time re-ran the backup and pruned the real one.
     */
    public static @Nullable ZonedDateTime lastRunFromBackups(List<BackupInfo> backups, @Nullable String schedule,
                                                             ZonedDateTime now) {
        if (schedule == null || !SCHEDULE.matcher(schedule).matches()) {
            return null;
        }
        var at = LocalTime.parse(schedule);
        return backups.stream()
                .filter(b -> b.id().startsWith(BACKUP_PREFIX))
                .map(b -> Instant.parse(b.createdAt()).atZone(now.getZone()))
                .filter(t -> t.toLocalDate().equals(now.toLocalDate()) && !t.toLocalTime().isBefore(at))
                .findFirst()
                .orElse(null);
    }

    /**
     * What the panel shows after "Last scheduled backup failed:" for a backup that was written but did not pass its
     * write check, or null when it passed.
     */
    public static @Nullable String scheduledCheckProblem(BackupInfo info) {
        var check = info.check();
        if (check == null || check == H2Maintenance.Outcome.PASSED) {
            return null;
        }
        return (check == H2Maintenance.Outcome.FAILED ? "the write check, so " + info.id() + " is kept marked: "
                : "the write check could not run on " + info.id() + ": ") + info.checkDetail();
    }

    /** Forget the in-process schedule marker, as a restart would. */
    public static void resetScheduleMarkerForTest() {
        lastScheduledRun = null;
        lastScheduledAt = null;
    }

    /** Called every minute by {@code DatabaseBackupScheduleJob}; runs the backup when it is due. */
    public static void runScheduledBackupIfDue() {
        var now = AppClock.now().atZone(TimezoneResolver.appZone());
        var schedule = schedule();
        if (!isDue(schedule, now, lastScheduledRun)) {
            return;
        }
        if (lastScheduledRun == null) {
            // First due tick since boot: was today's backup written before this process came up?
            var seeded = lastRunFromBackups(listBackups(), schedule, now);
            if (seeded != null) {
                lastScheduledRun = seeded.toLocalDate();
                lastScheduledAt = seeded.toInstant();
                return;
            }
        }
        lastScheduledRun = now.toLocalDate();
        lastScheduledAt = now.toInstant();
        try {
            var info = backupNow();
            lastScheduledError = scheduledCheckProblem(info);
            EventLogger.info(CATEGORY, "Scheduled backup wrote " + info.id());
        } catch (SQLException | IOException | RuntimeException e) {
            lastScheduledError = e.getMessage();
            EventLogger.error(CATEGORY, "Scheduled database backup failed: " + e.getMessage());
        }
    }

    // ---- restore, repair, cleanup ----

    public static RestartService.Plan requestRestore(String backupId) throws IOException {
        EventLogger.warn(CATEGORY, "Restoring the database from " + backupId + " on operator request — handing off to jclaw.sh");
        return RestartService.requestMaintenance("restore", List.of(backupId, "--yes"));
    }

    public static RestartService.Plan requestRepair() throws IOException {
        EventLogger.warn(CATEGORY, "Repairing the database on operator request — handing off to jclaw.sh");
        return RestartService.requestMaintenance("repair", List.of("--yes"));
    }

    /**
     * Compaction runs out of process, never at shutdown: {@code jclaw.sh stop} kills a JVM still stopping after 60 s and
     * Docker after its grace period, either of which would cut a shutdown-time compaction short.
     */
    public static RestartService.Plan requestCompact() throws IOException {
        EventLogger.warn(CATEGORY, "Compacting the database on operator request — handing off to jclaw.sh");
        return RestartService.requestMaintenance("compact", List.of("--yes"));
    }

    // ---- the credentials' old copies (JCLAW-1455) ----

    /**
     * Record a boot pass over the credentials in {@code dataDir}, and say when it left old copies a compaction would
     * remove. The pass calls this before it commits, so a failure here leaves nothing sealed that the record misses.
     */
    public static void recordCredentialPass(Path dataDir, int sealed, int rekeyed) throws IOException {
        var copies = CredentialCopies.read(dataDir);
        var next = copies.afterPass(sealed, rekeyed, AppClock.now());
        if (!next.equals(copies)) {
            next.write(dataDir);
        }
        if (next.due() != null && (sealed > 0 || rekeyed > 0)) {
            EventLogger.warn(CATEGORY, (next.due() == CredentialCopies.OldCopies.PLAINTEXT
                    ? "The data file still holds the credentials' old plaintext"
                    : "The data file still holds the credentials' copies under the previous secret")
                    + "; compact it from Settings → Database or with 'jclaw.sh compact'");
        }
    }

    /** Mask the values H2's trace file quotes, which can include a credential a write was refused with. */
    public static void maskTraces() {
        try {
            var masked = H2TraceMask.maskTraces(dataDir());
            if (masked > 0) {
                EventLogger.info(CATEGORY, "Masked %d quoted value(s) in H2's trace file".formatted(masked));
            }
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Could not mask the values in H2's trace file", e.getMessage());
        }
    }

    public static CredentialCopiesView credentialCopies() {
        var copies = CredentialCopies.read(dataDir());
        var due = copies.due();
        return new CredentialCopiesView(due == null ? null : due.name(), copies.encryptedAt(), copies.compactedAt());
    }

    /** Copy an uploaded backup into the backups directory under a name {@link #resolveBackup} accepts. */
    public static String storeUpload(Path uploaded) throws IOException {
        var check = H2Maintenance.validateBackup(uploaded);
        if (!check.ok()) {
            throw new IllegalArgumentException("Not an H2 backup: " + check.reason());
        }
        var dir = Files.createDirectories(backupsDir());
        var name = "upload-" + STAMP.format(AppClock.now()) + ".zip";
        Files.copy(uploaded, dir.resolve(name));
        return name;
    }

    /**
     * Why the intermediates cannot be cleaned up, or null when they can: the last repair must
     * have succeeded and the verdict must be Healthy now, with no corruption message since the
     * repair and every restored table readable. Until then the damaged file is the only route to
     * a second attempt.
     */
    public static @Nullable String cleanupUnavailableReason(H2Maintenance.@Nullable Manifest manifest,
                                                             DatabaseHealth.Assessment health,
                                                             List<DatabaseHealth.CorruptionEvent> events) {
        if (manifest == null) {
            return "No repair has left files behind.";
        }
        if (!manifest.ok()) {
            return "The last repair did not recover everything (" + manifest.summary() + "), so the damaged file is kept for another attempt.";
        }
        if (health.verdict() != DatabaseHealth.Verdict.HEALTHY) {
            return "The database is not healthy: " + health.reason();
        }
        var since = stampInstant(manifest.stamp());
        if (since != null && DatabaseHealth.anyEventSince(events, since)) {
            return "The trace file has logged a read failure since the repair.";
        }
        for (var t : manifest.tables()) {
            var dot = t.name().indexOf('.');
            var sql = "SELECT 1 FROM \"" + t.name().substring(0, dot) + "\".\"" + t.name().substring(dot + 1) + "\" LIMIT 1";
            try {
                JPA.em().createNativeQuery(sql).getResultList();
            } catch (RuntimeException e) {
                return "Table " + t.name() + " cannot be read: " + firstLine(e.getMessage());
            }
        }
        return null;
    }

    public static H2Maintenance.CleanResult clean() throws IOException {
        var manifest = H2Maintenance.latestManifest(dataDir());
        if (manifest == null) {
            return new H2Maintenance.CleanResult(false, "No repair has left files behind.", List.of(), 0);
        }
        var reason = cleanupUnavailableReason(manifest, assess(), DatabaseHealth.corruptionEvents(dataDir().resolve(H2Maintenance.TRACE_FILE)));
        if (reason != null) {
            return new H2Maintenance.CleanResult(false, reason, List.of(), 0);
        }
        var result = H2Maintenance.clean(dataDir(), manifest, false);
        if (result.ok()) {
            EventLogger.info(CATEGORY, "Removed the repair intermediates: " + result.deleted().size() + " files, "
                    + H2Maintenance.human(result.reclaimedBytes()) + " reclaimed");
        }
        return result;
    }

    public static @Nullable Instant stampInstant(String stamp) {
        try {
            return STAMP.parse(stamp, Instant::from);
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    // ---- status ----

    public static DatabaseHealth.Assessment assess() throws IOException {
        var events = DatabaseHealth.corruptionEvents(dataDir().resolve(H2Maintenance.TRACE_FILE));
        var trace = DatabaseHealth.summarize(events, AppClock.now());
        Long probeMs = null;
        String probeError = null;
        var seam = probeForTest;
        if (seam != null) {
            probeError = seam.error();
            probeMs = probeError == null ? 0L : null;
        } else {
            var started = System.nanoTime();
            try {
                // Its own transaction: a probe that fails inside the database dooms the one it runs in, and the status
                // request's would then answer 500 exactly when the database is unhealthy (JF-1084).
                Tx.inOwnTransaction(() -> {
                    if (probeFailsInDatabaseForTest) {
                        JPA.em().createNativeQuery("SELECT * FROM database_probe_unanswerable_in_test").getResultList();
                    }
                    return JPA.em().createNativeQuery("SELECT 1").getSingleResult();
                });
                probeMs = (System.nanoTime() - started) / 1_000_000;
            } catch (RuntimeException e) {
                probeError = firstLine(e.getMessage());
            }
        }
        return DatabaseHealth.assess(trace, probeMs, probeError);
    }

    public static Status status() throws IOException {
        var data = dataDir();
        var events = DatabaseHealth.corruptionEvents(data.resolve(H2Maintenance.TRACE_FILE));
        var health = assess();
        var manifest = H2Maintenance.latestManifest(data);
        var backups = listBackups();
        var newest = backups.isEmpty() ? null : backups.getFirst();
        Long age = null;
        if (newest != null) {
            age = Duration.between(Instant.parse(newest.createdAt()), AppClock.now()).toSeconds();
        }
        var cleanupReason = cleanupUnavailableReason(manifest, health, events);
        var maintenance = RestartService.unavailableReason();
        var scheduledAt = lastScheduledAt;
        var first = health.trace().firstAt();
        var stats = DatabaseSize.fileStats();
        var flagAtPercent = DatabaseSize.flagAtPercent();
        var flagAtMb = DatabaseSize.flagAtMb();
        return new Status(health.verdict().name(), health.reason(),
                sizeOf(data.resolve(H2Maintenance.DATA_FILE)), sizeOf(data.resolve(H2Maintenance.TRACE_FILE)),
                preRestoreBytes(data),
                manifest == null ? 0 : manifest.intermediateBytes(),
                freeBytes(data), Constants.FULL_VERSION,
                health.probeMs(), DbPoolStats.snapshot().orElse(null),
                health.trace().last24h(), health.trace().last7d(), first == null ? null : first.toString(),
                newest == null ? null : newest.createdAt(), age,
                backups, backupsDirAsNamed().toString(), retention(), schedule(),
                TimezoneResolver.browserId(TimezoneResolver.appZone()),
                scheduledAt == null ? null : scheduledAt.toString(), lastScheduledError,
                manifest, cleanupReason == null, cleanupReason,
                lastOperation(),
                maintenance == null, maintenance,
                credentialCopies(), listUpgradeCopies(),
                stats == null ? null : stats.reclaimableBytes(), flagAtPercent, flagAtMb,
                DatabaseSize.flagged(stats, flagAtPercent, flagAtMb));
    }

    static long sizeOf(Path path) {
        try {
            return Files.isRegularFile(path) ? Files.size(path) : 0;
        } catch (IOException _) {
            return 0;
        }
    }

    private static long preRestoreBytes(Path data) {
        try {
            return H2Maintenance.preRestoreBytes(data);
        } catch (IOException | UncheckedIOException _) {
            // A backup finishing on another request deletes the copies while they are being added up.
            return 0;
        }
    }

    static long freeBytes(Path dir) {
        try {
            var probe = Files.isDirectory(dir) ? dir : dir.getParent();
            return probe == null ? 0 : Files.getFileStore(probe).getUsableSpace();
        } catch (IOException _) {
            return 0;
        }
    }

    /** {@link #STATUS_FILE}; each test JVM, which shares the checkout, keeps its own. */
    public static Path statusFile() {
        return RestartService.restartFile(Path.of(STATUS_FILE).getFileName().toString());
    }

    public static @Nullable LastOperation lastOperation() {
        var file = statusFile();
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            var json = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            return new LastOperation(str(json, "op"), str(json, "phase"), str(json, "message"),
                    str(json, "startedAt"), str(json, "backup"));
        } catch (IOException | RuntimeException _) {
            // A torn read while the helper is mid-write; the next poll gets a whole file.
            return null;
        }
    }

    private static @Nullable String str(JsonObject json, String key) {
        return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsString() : null;
    }

    private static String firstLine(@Nullable String message) {
        if (message == null) {
            return "";
        }
        var nl = message.indexOf('\n');
        return nl < 0 ? message : message.substring(0, nl);
    }
}
