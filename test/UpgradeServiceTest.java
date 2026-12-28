import agents.SkillLoader;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;
import services.SystemEvents;
import services.UpgradeService;
import utils.OwnFolders;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

/**
 * Covers what an upgrade WOULD run and when it refuses. The spawn itself is
 * never exercised — this test JVM runs from a developer clone, which is exactly
 * the case the service refuses — so {@code spawnerForTest} intercepts the
 * handoff and the assertions land on the composed command.
 */
class UpgradeServiceTest extends UnitTest {

    @BeforeEach
    void noEvents() throws IOException {
        Files.deleteIfExists(SystemEvents.file());
    }

    @AfterEach
    void clearSeams() throws IOException {
        UpgradeService.spawnerForTest = null;
        UpgradeService.latestVersionForTest = null;
        Files.deleteIfExists(SystemEvents.file());
    }

    @Test
    void versionComparisonIsNumericNotLexical() {
        // The trap this guards: "0.17.9" > "0.17.10" as strings, so a lexical
        // compare would hide every tenth release.
        assertTrue(UpgradeService.isNewer("0.17.10", "0.17.9"));
        assertFalse(UpgradeService.isNewer("0.17.9", "0.17.10"));

        assertTrue(UpgradeService.isNewer("0.17.50", "0.17.49"));
        assertTrue(UpgradeService.isNewer("0.18.0", "0.17.99"));
        assertTrue(UpgradeService.isNewer("1.0.0", "0.99.99"));

        assertFalse(UpgradeService.isNewer("0.17.49", "0.17.49"));
        assertFalse(UpgradeService.isNewer("0.17.48", "0.17.49"));
    }

    @Test
    void versionComparisonToleratesTagsAndShortVersions() {
        // Release tags carry a leading v; application.version never does.
        assertTrue(UpgradeService.isNewer("v0.17.50", "0.17.49"));
        assertFalse(UpgradeService.isNewer("v0.17.49", "v0.17.49"));

        // A missing component reads as 0, so 0.18 outranks 0.17.49.
        assertTrue(UpgradeService.isNewer("0.18", "0.17.49"));
        assertFalse(UpgradeService.isNewer("0.17", "0.17.1"));
    }

    @Test
    void unresolvedVersionsNeverReportAnUpgrade() {
        // latestVersion() returns null when GitHub is unreachable. The preflight
        // feeds that straight into isNewer, so a null must read as "no upgrade"
        // rather than throwing or, worse, offering a button with no target.
        assertFalse(UpgradeService.isNewer(null, "0.17.49"));
        assertFalse(UpgradeService.isNewer("0.17.50", null));
    }

    @Test
    void planPinsTheTargetVersionIntoTheArgv() {
        var plan = UpgradeService.planFor("/opt/jclaw/jclaw.sh", 9100, "0.17.50");

        assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", "9100", "upgrade", "--yes", "--version",
                "v0.17.50"), plan.command());
        assertEquals("0.17.50", plan.targetVersion());
        assertTrue(UpgradeService.plan("0.17.50").command().getFirst().endsWith("jclaw.sh"));
    }

    @Test
    void anUpgradeOnTheDefaultPortStillNamesIt() {
        assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", "9000", "upgrade", "--yes", "--version",
                "v0.17.50"), UpgradeService.planFor("/opt/jclaw/jclaw.sh", 9000, "0.17.50").command());
    }

    @Test
    void anUpgradeHandsJclawShThePortThisInstanceListensOn() {
        assertEquals(List.of("--backend-port", Play.configuration.getProperty("http.port")),
                UpgradeService.plan("0.17.50").command().subList(1, 3));
    }

    @Test
    void planNormalizesAVPrefixedTarget() {
        // The UI shows the tag as GitHub reports it ("v0.17.50"), so the POST can
        // carry either form; the argv must not end up with "--version vv0.17.50".
        assertTrue(UpgradeService.plan("v0.17.50").command().contains("v0.17.50"));
        assertFalse(UpgradeService.plan("v0.17.50").command().contains("vv0.17.50"));
    }

    @Test
    void planWithoutATargetLetsTheHelperResolveTheLatest() {
        assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", "9100", "upgrade", "--yes"),
                UpgradeService.planFor("/opt/jclaw/jclaw.sh", 9100, null).command());
    }

    @Test
    void alwaysPassesYesSoTheDetachedHelperNeverBlocksOnAPrompt() {
        // The helper runs with no controlling terminal. Without --yes it would
        // refuse rather than prompt, and the upgrade would die silently in
        // logs/upgrade.log after the operator had already confirmed in the UI.
        assertTrue(UpgradeService.plan("0.17.50").command().contains("--yes"));
        assertTrue(UpgradeService.plan(null).command().contains("--yes"));
    }

    @Test
    void aSourceCheckoutIsRefused() {
        // This suite runs from the repo, so app/ is present — the same signal
        // do_start_prod and jclaw.sh's upgrade guard use.
        var reason = UpgradeService.unavailableReason();
        assertNotNull(reason, "a source checkout must report why it cannot upgrade");
        assertTrue(reason.contains("git pull"), "reason should point at git pull: " + reason);
    }

    @Test
    void aContainerIsToldToRunTheDockerInstallerAgainOnTheHost() {
        assertEquals("This instance runs in a container — upgrade it by running install-docker.sh again on the "
                + "host, in the folder that holds docker-compose.yml: curl -fsSL "
                + "https://github.com/tsukhani/jclaw/releases/latest/download/install-docker.sh | sh",
                UpgradeService.unavailableReason(false, true));
    }

    @Test
    void aForksContainerIsPointedAtTheForksInstaller() {
        Play.configuration.setProperty("jclaw.upgrade.repo", "someone/jclaw-fork");
        try {
            assertEquals("This instance runs in a container — upgrade it by running install-docker.sh again on the "
                    + "host, in the folder that holds docker-compose.yml: curl -fsSL "
                    + "https://github.com/someone/jclaw-fork/releases/latest/download/install-docker.sh | sh",
                    UpgradeService.unavailableReason(false, true));
        } finally {
            Play.configuration.remove("jclaw.upgrade.repo");
        }
    }

    @Test
    void aSourceCheckoutInsideAContainerIsStillToldToPull() {
        assertEquals("This is a source checkout — update it with 'git pull'.",
                UpgradeService.unavailableReason(true, true));
    }

    /** An upgrade writes nothing beside the install, so only the install itself has to be writable, as in jclaw.sh. */
    @Test
    void onlyAnInstallThatIsNotWritableItselfIsRefused(@TempDir Path tmp) throws IOException {
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")), "root writes past any permission");
        var checkout = Play.applicationPath;
        var install = Files.createDirectories(tmp.toRealPath().resolve("beside/jclaw"));
        assertTrue(Files.writeString(install.resolve("jclaw.sh"), "#!/bin/sh\n").toFile().setExecutable(true));
        Play.applicationPath = install.toFile();
        try {
            assertNull(reasonWith(install.getParent()));
            assertEquals(install + " is not writable — the upgrade needs to replace it in place.", reasonWith(install));
        } finally {
            Play.applicationPath = checkout;
        }
    }

    private static @Nullable String reasonWith(Path unwritable) throws IOException {
        Files.setPosixFilePermissions(unwritable, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            return UpgradeService.unavailableReason(false, false);
        } finally {
            Files.setPosixFilePermissions(unwritable, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void requestUpgradeRefusesBeforeSpawningAnything() {
        var spawned = new ArrayList<UpgradeService.Plan>();
        UpgradeService.spawnerForTest = spawned::add;
        UpgradeService.latestVersionForTest = "99.0.0";

        // Refusal has to happen ahead of the spawn: a helper launched against an
        // install it cannot upgrade would have already stopped the app by the
        // time it worked that out.
        assertThrows(IllegalStateException.class, () -> UpgradeService.requestUpgrade(null));
        assertTrue(spawned.isEmpty(), "nothing may be spawned when the install is unsupported");
        assertEquals(List.of(), SystemEvents.allForTest(), "a refused upgrade leaves no boot anything to report");
    }

    @Test
    void anUpgradeRecordsItsEventForTheNextBootBeforeTheHelperIsSpawned() throws IOException {
        var seenAtSpawn = new ArrayList<List<String>>();
        UpgradeService.spawnerForTest = _ -> seenAtSpawn.add(described(SystemEvents.allForTest()));

        var plan = UpgradeService.handOff(UpgradeService.plan("1.0.40"));

        assertEquals("1.0.40", plan.targetVersion());
        var recorded = List.of("upgrade asked by null in conversation null for 1.0.40, undelivered");
        assertEquals(List.of(recorded), seenAtSpawn, "recorded before the helper, since the JVM it stops runs nothing after");
        assertEquals(recorded, described(SystemEvents.allForTest()));
    }

    @Test
    void anUpgradeWhoseHelperCannotStartForgetsItsEvent() {
        UpgradeService.spawnerForTest = _ -> {
            throw new IllegalStateException("no such file: jclaw.sh");
        };

        var plan = UpgradeService.plan("1.0.40");
        var thrown = assertThrows(IllegalStateException.class, () -> UpgradeService.handOff(plan));

        assertEquals("no such file: jclaw.sh", thrown.getMessage());
        assertEquals(List.of(), SystemEvents.allForTest(), "JClaw stays up, so no boot reports it");
    }

    @Test
    void anUpgradeHandOffWithoutTheStubIsRefusedInTestModeAndRecordsNothing() {
        var plan = UpgradeService.plan("1.0.40");
        var thrown = assertThrows(IllegalStateException.class, () -> UpgradeService.handOff(plan));

        assertEquals("Refusing to spawn the upgrade helper in test mode without spawnerForTest", thrown.getMessage());
        assertEquals(List.of(), SystemEvents.allForTest());
    }

    @Test
    void aHandOffRefusesATargetThatIsNotAReleaseVersionBeforeRecordingOrSpawningAnything() {
        var spawned = new ArrayList<UpgradeService.Plan>();
        UpgradeService.spawnerForTest = spawned::add;
        var forged = new UpgradeService.Plan(List.of("jclaw.sh", "upgrade", "--yes", "--version", "v99.0.0/../evil"),
                "1.0.39", "99.0.0/../evil", "bundle");

        var thrown = assertThrows(IllegalArgumentException.class, () -> UpgradeService.handOff(forged));

        assertEquals("Not a release version: '99.0.0/../evil' — expected MAJOR.MINOR.PATCH, for example 0.17.78.",
                thrown.getMessage());
        assertEquals(List.of(), spawned);
        assertEquals(List.of(), SystemEvents.allForTest());
    }

    /** The latest release is looked up in between, over the network. */
    @Test
    void aHandOffIsRefusedOnceALinkToAFolderOfJClawsOwnHasChanged(@TempDir Path tmp) throws IOException {
        var spawned = new ArrayList<UpgradeService.Plan>();
        UpgradeService.spawnerForTest = spawned::add;
        var root = tmp.toRealPath();
        var skills = Files.createDirectory(root.resolve("skills"));
        var link = Files.createSymbolicLink(root.resolve("link"), skills);
        SkillsPathFixture.point(link);
        try {
            var plan = UpgradeService.plan("1.0.40");
            assertEquals(skills, SkillLoader.globalSkillsPath());
            Files.delete(link);
            Files.createDirectory(link);

            var thrown = assertThrows(IllegalStateException.class, () -> UpgradeService.handOff(plan));

            assertEquals("Cannot upgrade: " + OwnFolders.changedLink(), thrown.getMessage());
            assertTrue(thrown.getMessage().startsWith("Cannot upgrade: " + link + " led to " + skills + " when JClaw started"),
                    thrown.getMessage());
            assertEquals(List.of(), spawned);
            assertEquals(List.of(), SystemEvents.allForTest(), "JClaw stays up, so no boot reports it");
        } finally {
            SkillsPathFixture.restore();
        }
    }

    /**
     * A source checkout is refused before {@code handOff}, so no test drives {@code requestUpgrade} to it: this pins
     * that the request goes through it, and that nothing else does.
     */
    @Test
    void onlyRequestUpgradeHandsOffAndOnlyTheHandOffSpawnsTheHelper() {
        assertEquals(List.of("requestUpgrade"), callersInUpgradeService("handOff"));
        assertEquals(List.of("handOff"), callersInUpgradeService("spawn"));
    }

    /** The methods anywhere in {@code app/} that call {@code UpgradeService.<method>}, by name. */
    private static List<String> callersInUpgradeService(String method) {
        return ArchitectureTest.APP_CLASSES.stream()
                .flatMap(c -> c.getMethodCallsFromSelf().stream())
                .filter(call -> call.getTargetOwner().getName().equals(UpgradeService.class.getName())
                        && call.getName().equals(method))
                .map(call -> call.getOrigin().getOwner().getName().equals(UpgradeService.class.getName())
                        ? call.getOrigin().getName() : call.getOrigin().getFullName())
                .distinct()
                .toList();
    }

    private static List<String> described(List<SystemEvents.SystemEvent> events) {
        return events.stream().map(e -> "%s asked by %s in conversation %s for %s, %s".formatted(e.kind().subcommand(),
                e.agent(), e.conversationId(), e.detail(), e.deliveredAt() == null ? "undelivered" : "delivered"))
                .toList();
    }

    @Test
    void installKindSelectsTheReleaseAssetForThisTree() {
        // A developer clone has no framework/ + play launcher pair, so it reads
        // as "dist". The distinction is load-bearing: swapping a bundle install
        // for a dist tree would leave it with no launcher to start.
        assertEquals("dist", UpgradeService.installKind());
    }

    @Test
    void currentVersionComesFromApplicationConf() {
        var version = UpgradeService.currentVersion();
        assertNotNull(version);
        assertTrue(version.matches("\\d+\\.\\d+\\.\\d+"), "unexpected version shape: " + version);
    }

    @Test
    void aReleasePayloadYieldsItsVersionAndNotes() throws IOException {
        var release = UpgradeService.parseRelease("""
                {"tag_name": "v0.18.83", "body": "### Fixes\\n\\n- **A fix.**\\n\\n"}
                """);
        assertEquals("0.18.83", release.version());
        assertEquals("### Fixes\n\n- **A fix.**", release.notes());
    }

    @Test
    void aReleaseWithoutNotesReportsNone() throws IOException {
        // GitHub sends "body": null for a release published with no description.
        assertNull(UpgradeService.parseRelease("""
                {"tag_name": "v0.18.83", "body": null}
                """).notes());
        assertNull(UpgradeService.parseRelease("""
                {"tag_name": "v0.18.83", "body": "  \\n "}
                """).notes());
        assertNull(UpgradeService.parseRelease("""
                {"tag_name": "v0.18.83"}
                """).notes());
    }

    @Test
    void aReleasePayloadWithoutATagIsRefused() {
        assertThrows(IOException.class, () -> UpgradeService.parseRelease("""
                {"tag_name": null, "body": "notes"}
                """));
    }
}
