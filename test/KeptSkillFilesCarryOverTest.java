import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import services.KeptSkillFiles;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;


/** JF-405: what an update carries from a skill's old copy into the new one it stages. */
class KeptSkillFilesCarryOverTest extends UnitTest {

    private Path root;
    private Path oldCopy;
    private Path newVersion;
    private Path staging;

    @BeforeEach
    void folders() throws IOException {
        root = Files.createTempDirectory("jf405-");
        oldCopy = Files.createDirectories(root.resolve("old"));
        newVersion = Files.createDirectories(root.resolve("library"));
        staging = Files.createDirectories(root.resolve("staging"));
        Files.writeString(oldCopy.resolve("SKILL.md"), "v1");
        Files.writeString(newVersion.resolve("SKILL.md"), "v2");
        Files.writeString(staging.resolve("SKILL.md"), "v2");
    }

    @AfterEach
    void cleanUp() throws IOException {
        deleteTree(root);
    }

    @Test
    void theCredentialsFilesAndAFilledInExampleComeOverWithTheirPermissions() throws IOException {
        Files.createDirectories(oldCopy.resolve("credentials"));
        Files.writeString(oldCopy.resolve("credentials/nas.env"), "NAS_PASS=fake-nas-jf405\n");
        Files.setPosixFilePermissions(oldCopy.resolve("credentials/nas.env"), PosixFilePermissions.fromString("rw-------"));
        Files.writeString(oldCopy.resolve("config.env"), "NAS_URL=https://nas.example.org\n");
        Files.writeString(newVersion.resolve("config.env.example"), "NAS_URL=\n");

        assertEquals(List.of("config.env", "credentials/nas.env"),
                KeptSkillFiles.carryOver(oldCopy, newVersion, staging));
        assertEquals("NAS_PASS=fake-nas-jf405\n", Files.readString(staging.resolve("credentials/nas.env")));
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(staging.resolve("credentials/nas.env"))));
        assertEquals("NAS_URL=https://nas.example.org\n", Files.readString(staging.resolve("config.env")));
        assertEquals("v2", Files.readString(staging.resolve("SKILL.md")), "nothing else in the old copy comes over");
    }

    /**
     * JF-412: a library skill in the old format keeps blank placeholders under credentials/, so the operator's file
     * replaces one.
     */
    @Test
    void aBlankedCredentialsFileTheNewVersionShipsGivesWayToTheOperatorsFile() throws IOException {
        Files.createDirectories(oldCopy.resolve("credentials"));
        Files.writeString(oldCopy.resolve("credentials/api.json"), "{\"key\":\"fake-key-jf412\"}");
        Files.setPosixFilePermissions(oldCopy.resolve("credentials/api.json"), PosixFilePermissions.fromString("rw-------"));
        for (var copy : List.of(newVersion, staging)) {
            Files.createDirectories(copy.resolve("credentials"));
            Files.writeString(copy.resolve("credentials/api.json"), "{\"key\":\"\"}");
        }

        assertEquals(List.of("credentials/api.json"), KeptSkillFiles.carryOver(oldCopy, newVersion, staging));
        assertEquals("{\"key\":\"fake-key-jf412\"}", Files.readString(staging.resolve("credentials/api.json")));
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(staging.resolve("credentials/api.json"))));
    }

    @Test
    void aConfigTheNewVersionShipsBesideItsExampleKeepsTheLibrarysContent() throws IOException {
        Files.writeString(oldCopy.resolve("config.env"), "NAS_URL=https://nas.example.org\n");
        Files.writeString(newVersion.resolve("config.env.example"), "NAS_URL=\n");
        Files.writeString(newVersion.resolve("config.env"), "NAS_URL=https://default.example.org\n");
        Files.writeString(staging.resolve("config.env"), "NAS_URL=https://default.example.org\n");

        assertEquals(List.of(), KeptSkillFiles.carryOver(oldCopy, newVersion, staging));
        assertEquals("NAS_URL=https://default.example.org\n", Files.readString(staging.resolve("config.env")));
    }

    @Test
    void aStagedCredentialsFileThatIsALinkIsNotWrittenThrough() throws IOException {
        var outside = Files.writeString(root.resolve("outside.json"), "outside-jf412");
        Files.createDirectories(oldCopy.resolve("credentials"));
        Files.writeString(oldCopy.resolve("credentials/api.json"), "{\"key\":\"fake-key-jf412\"}");
        Files.createDirectories(staging.resolve("credentials"));
        Files.createSymbolicLink(staging.resolve("credentials/api.json"), outside);

        assertEquals(List.of(), KeptSkillFiles.carryOver(oldCopy, newVersion, staging));
        assertEquals("outside-jf412", Files.readString(outside));
    }

    @Test
    void aLinkIsNeverCarriedOver() throws IOException {
        var outside = Files.writeString(root.resolve("outside.txt"), "outside-jf405");
        Files.createDirectories(oldCopy.resolve("credentials"));
        Files.createSymbolicLink(oldCopy.resolve("credentials/linked"), outside);
        Files.writeString(oldCopy.resolve("credentials/real.env"), "REAL_KEY=real-jf405\n");

        assertEquals(List.of("credentials/real.env"), KeptSkillFiles.carryOver(oldCopy, newVersion, staging));
        assertEquals(false, Files.exists(staging.resolve("credentials/linked"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void aStagedFolderThatBecameALinkIsNotWrittenThrough() throws IOException {
        var outside = Files.createDirectories(root.resolve("outside"));
        Files.createDirectories(oldCopy.resolve("credentials"));
        Files.writeString(oldCopy.resolve("credentials/nas.env"), "NAS_PASS=fake-nas-jf405\n");
        Files.createSymbolicLink(staging.resolve("credentials"), outside);

        assertEquals(List.of(), KeptSkillFiles.carryOver(oldCopy, newVersion, staging));
        try (var files = Files.list(outside)) {
            assertEquals(List.of(), files.toList());
        }
    }

    @Test
    void anOldCopyWithNothingToCarryAddsNothing() throws IOException {
        Files.writeString(oldCopy.resolve("notes.md"), "the agent's own notes");

        assertEquals(List.of(), KeptSkillFiles.carryOver(oldCopy, newVersion, staging));
        try (var files = Files.list(staging)) {
            assertEquals(List.of("SKILL.md"), files.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void aCopyThatCannotWriteThrowsRatherThanFinishingHalfway() throws IOException {
        Files.createDirectories(oldCopy.resolve("credentials"));
        Files.writeString(oldCopy.resolve("credentials/nas.env"), "NAS_PASS=fake-nas-jf405\n");
        Files.writeString(staging.resolve("credentials"), "a file where the folder must go");

        assertThrows(IOException.class, () -> KeptSkillFiles.carryOver(oldCopy, newVersion, staging));
    }

    @Test
    void aFifoSwappedInAtAFolderOnAKeptPathIsSkippedAtOnceAndTheSkipIsLogged() throws Exception {
        Files.createDirectories(oldCopy.resolve("credentials/sub"));
        Files.writeString(oldCopy.resolve("credentials/a.env"), "A_KEY=fake-a-jf861\n");
        Files.writeString(oldCopy.resolve("credentials/sub/b.env"), "B_KEY=fake-b-jf861\n");
        var sub = oldCopy.resolve("credentials/sub");

        var carried = FifoFixture.withoutWaitingOn(sub, () -> carryOverSwappingAt("credentials/a.env", () -> {
            deleteTree(sub);
            FifoFixture.make(sub);
        }));

        assertEquals(new Carried(List.of("credentials/a.env"),
                List.of(KeptSkillFiles.PATH_CHANGED.formatted("credentials/sub/b.env", "old"))), carried);
        assertEquals("A_KEY=fake-a-jf861\n", Files.readString(staging.resolve("credentials/a.env")));
        assertFalse(Files.exists(staging.resolve("credentials/sub"), LinkOption.NOFOLLOW_LINKS));
        assertTrue(FifoFixture.isFifo(sub));
    }

    @Test
    void aFileSwappedInAtAFolderOnAKeptPathIsSkippedAndTheSkipIsLogged() throws Exception {
        Files.createDirectories(oldCopy.resolve("credentials"));
        Files.writeString(oldCopy.resolve("credentials/nas.env"), "NAS_PASS=fake-nas-jf861\n");
        Files.writeString(oldCopy.resolve("config.env"), "NAS_URL=https://nas.example.org\n");
        Files.writeString(newVersion.resolve("config.env.example"), "NAS_URL=\n");
        var credentials = oldCopy.resolve("credentials");

        var carried = carryOverSwappingAt("config.env", () -> {
            deleteTree(credentials);
            Files.writeString(credentials, "the agent's own");
        });

        assertEquals(new Carried(List.of("config.env"),
                List.of(KeptSkillFiles.PATH_CHANGED.formatted("credentials/nas.env", "old"))), carried);
        assertFalse(Files.exists(staging.resolve("credentials"), LinkOption.NOFOLLOW_LINKS));
        assertEquals("the agent's own", Files.readString(credentials));
    }

    /** Pins openOldCopy's by-path check, which refuses a FIFO left in place before the handle-level read in openFolder runs. */
    @Test
    void anOldCopyLeftAsAFifoCarriesNothing() throws Exception {
        deleteTree(oldCopy);
        FifoFixture.make(oldCopy);

        assertEquals(List.of(), FifoFixture.withoutWaitingOn(oldCopy,
                () -> KeptSkillFiles.carryOver(oldCopy, newVersion, staging)));
        assertTrue(FifoFixture.isFifo(oldCopy));
    }

    /** What {@link KeptSkillFiles#carryOver} carried, and the warnings it logged. */
    private record Carried(List<String> paths, List<String> warnings) {}

    /** {@link KeptSkillFiles#carryOver} with {@code swap} run as an agent's shell would, just before {@code path} is opened. */
    private Carried carryOverSwappingAt(String path, Swap swap) {
        var paths = new AtomicReference<List<String>>();
        var done = new AtomicBoolean();
        var logged = EventLogger.captureForTest(() -> {
            try {
                paths.set(KeptSkillFiles.callWithOpenHookForTest(opened -> {
                    if (!opened.equals(path) || !done.compareAndSet(false, true)) return;
                    try {
                        swap.run();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }, () -> KeptSkillFiles.carryOver(oldCopy, newVersion, staging)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        assertTrue(done.get(), "no file " + path + " was opened");
        return new Carried(paths.get(), logged.stream().filter(e -> "WARN".equals(e.level()))
                .map(EventLogger.Captured::message).toList());
    }

    @FunctionalInterface
    private interface Swap {
        void run() throws IOException, InterruptedException;
    }

    private static void deleteTree(Path path) throws IOException {
        try (var walk = Files.walk(path)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
