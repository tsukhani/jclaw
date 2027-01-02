import agents.ToolContext;
import com.google.gson.JsonObject;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.BackgroundProcesses;
import services.ConfigService;
import services.EventLogger;
import tools.ShellExecTool;
import utils.AppClock;
import utils.TestJvm;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

class BackgroundProcessesTest extends TransactionalUnitTest {

    private static final String AGENT = "bg-process-agent";
    private static final String CALLEE = "bg-process-callee";
    /** {@link #AGENT} in another letter case: the same folder where the disk ignores that. */
    private static final String TWIN = "BG-process-agent";

    /** Every command here ends in a background process that holds fd 3 until it is stopped, so any grace finds it. */
    private static final Duration LEFT_RUNNING_GRACE = Duration.ofMillis(50);

    private static final Path NO_LSOF = Path.of("/nonexistent-jf1787/lsof");
    /** What an lsof that answers nothing gets before it is cut off. */
    private static final Duration SHORT_TIMEOUT = Duration.ofMillis(300);
    /** What one that prints part of its answer and hangs gets: enough for a busy machine to start it. */
    private static final Duration PARTIAL_ANSWER_TIMEOUT = Duration.ofSeconds(2);

    private ShellExecTool tool;
    private Agent agent;

    @BeforeEach
    void setup() {
        // shell.sandbox is process-global and read on every exec.
        ShellSandboxDefaults.resetUnconfined();
        Fixtures.deleteDatabase();
        cleanup();
        tool = new ShellExecTool();
        agent = AgentService.create(AGENT, "openrouter", "gpt-4.1");
        ConfigService.set("shell.allowlist", "echo,sleep,sh,python3");
    }

    @AfterEach
    void teardown() {
        sleepers("sleep 4751", "sleep 4752", "sleep 4753", "sleep 4754", "sleep 4755", "sleep 4756", "sleep 4757",
                "sleep 4758", "sleep 4759", "sleep 4760", "sleep 4761", "sleep 4762", "sleep 4763", "sleep 4764",
                "sleep 4765", "sleep 4766", "sleep 4767", "sleep 4768", "sleep 4769", "sleep 4770", "sleep 4775",
                "sleep 4776", "sleep 4777", "sleep 4778", "sleep 4779", "sleep 4780", "sleep 4781",
                "sleep 4782", "sleep 4783", "sleep 4784", "sleep 4785", "sleep 4786", "sleep 4787", "sleep 4788",
                "sleep 4789", "sleep 4810", "sleep 4811")
                .forEach(ProcessHandle::destroyForcibly);
        ConfigService.delete(BackgroundProcesses.LIFETIME_KEY);
        ShellSandboxDefaults.reset();
    }

    @AfterAll
    static void cleanup() {
        for (var name : List.of(AGENT, CALLEE, TWIN)) {
            var workspace = AgentService.workspaceRoot().resolve(name);
            // A link a test put there goes alone: what it leads to is another folder's to delete.
            if (Files.isSymbolicLink(workspace)) assertDoesNotThrow(() -> Files.delete(workspace));
            else deleteDir(workspace);
        }
    }

    @Test
    void whatACommandLeftRunningIsListedWithTheConversationThatStartedIt() {
        execIn(4242L, "sleep 4751 & echo started");
        var entry = awaitListed("sleep 4751");
        assertEquals(4242L, entry.conversationId());
        assertEquals(AGENT, entry.agentName());
        assertTrue(Path.of(entry.outputFile()).getFileName().toString().startsWith("c4242-"), entry.outputFile());
        assertNotNull(entry.started());
    }

    @Test
    void aProcessThatRedirectsItsOwnOutputIsStillFound() {
        execIn(null, "sleep 4752 > /dev/null 2>&1 & echo started");
        var entry = awaitListed("sleep 4752");
        assertNull(entry.conversationId());
    }

    @Test
    void stopEndsTheProcessWithItsDescendantsAndNothingElse() {
        execIn(1L, "sh -c 'sleep 4753; echo done' & echo started");
        awaitListed("sleep 4753");
        var shell = BackgroundProcesses.list(List.of(agent)).stream()
                .filter(e -> !e.command().endsWith("sleep 4753")).findFirst().orElseThrow();

        assertFalse(BackgroundProcesses.stop(agent, ProcessHandle.current().pid()), "never this JVM");
        assertFalse(BackgroundProcesses.stop(agent, 1), "never a process the workspace did not start");
        assertTrue(BackgroundProcesses.stop(agent, shell.pid()));
        awaitGone("sleep 4753");
    }

    /** The JDK looks once at a process it did not start itself, then not again for 300 ms. The quickest of five, for a busy machine. */
    @Test
    void stoppingAProcessThatEndsAtOnceDoesNotWaitForTheJdkToReportItsExit() throws Exception {
        var quickest = Duration.ofDays(1);
        for (int i = 0; i < 5; i++) {
            var orphan = startedByAShellThatEnded("sleep 4781");
            long from = System.nanoTime();
            BackgroundProcesses.terminate(orphan);
            var took = Duration.ofNanos(System.nanoTime() - from);
            assertFalse(orphan.isAlive(), "stopped once terminate returns");
            if (took.compareTo(quickest) < 0) quickest = took;
        }
        assertTrue(quickest.compareTo(Duration.ofMillis(300)) < 0, "the quickest stop took " + quickest.toMillis() + " ms");
    }

    @Test
    void aProcessThatIgnoresSigtermIsKilledOnceItsHalfSecondIsOver() throws Exception {
        var stubborn = new ProcessBuilder("/bin/sh", "-c", "trap '' TERM; echo ready; while :; do sleep 0.05; done").start();
        try (var out = stubborn.inputReader()) {
            assertEquals("ready", out.readLine());
            long from = System.nanoTime();
            BackgroundProcesses.terminate(stubborn.toHandle());
            var took = Duration.ofNanos(System.nanoTime() - from);
            assertTrue(took.compareTo(Duration.ofMillis(500)) >= 0, "it had only " + took.toMillis() + " ms to stop");
            assertEquals(128 + 9, stubborn.waitFor(), "ended by SIGKILL");
        } finally {
            stubborn.destroyForcibly();
        }
    }

    @Test
    void theSweepStopsAProcessOnlyOnceItsLifetimeHasPassed() {
        execIn(1L, "sleep 4754 & echo started");
        var started = awaitListed("sleep 4754").started();
        AppClock.runWith(Clock.fixed(started.plus(Duration.ofHours(23)), ZoneOffset.UTC),
                () -> BackgroundProcesses.sweep(List.of(agent)));
        assertEquals(1, sleepers("sleep 4754").size(), "within its 24 hours");

        ConfigService.set(BackgroundProcesses.LIFETIME_KEY, "0");
        AppClock.runWith(Clock.fixed(started.plus(Duration.ofDays(400)), ZoneOffset.UTC),
                () -> BackgroundProcesses.sweep(List.of(agent)));
        assertEquals(1, sleepers("sleep 4754").size(), "0 never stops one");

        ConfigService.delete(BackgroundProcesses.LIFETIME_KEY);
        AppClock.runWith(Clock.fixed(started.plus(Duration.ofHours(25)), ZoneOffset.UTC),
                () -> BackgroundProcesses.sweep(List.of(agent)));
        awaitGone("sleep 4754");
    }

    @Test
    void deletingAConversationStopsOnlyWhatItLeftRunning() {
        execIn(5001L, "sleep 4755 & echo started");
        execIn(5002L, "sleep 4756 & echo started");
        awaitListed("sleep 4755");
        awaitListed("sleep 4756");

        BackgroundProcesses.stopForConversations(List.of(BackgroundProcesses.workspaceOf(AGENT)), List.of(5001L));

        awaitGone("sleep 4755");
        assertEquals(1, sleepers("sleep 4756").size(), "another conversation's process keeps running");
    }

    @Test
    void theSweepEmptiesAHeldFileOverTheCapAndDeletesOnlyStaleOnesNothingHolds() throws Exception {
        execIn(1L, "sleep 4757 & echo started");
        var held = Path.of(awaitListed("sleep 4757").outputFile());
        // Past the cap, sparse so it costs no disk.
        try (var raf = new RandomAccessFile(held.toFile(), "rw")) {
            raf.setLength(17L * 1024 * 1024);
        }
        var dir = held.getParent();
        var old = FileTime.from(Instant.now().minus(Duration.ofDays(3)));
        var stale = Files.writeString(dir.resolve(UUID.randomUUID() + ".log"), "old");
        Files.setLastModifiedTime(stale, old);
        var fresh = Files.writeString(dir.resolve(UUID.randomUUID() + ".log"), "new");
        var agentsOwn = Files.writeString(dir.resolve("notes.txt"), "mine");
        Files.setLastModifiedTime(agentsOwn, old);

        BackgroundProcesses.sweep(List.of(agent));

        assertEquals(0, Files.size(held), "a held file over the cap is emptied");
        assertEquals(1, sleepers("sleep 4757").size(), "its writer keeps running");
        assertFalse(Files.exists(stale), "a stale file nothing holds is deleted");
        assertTrue(Files.exists(fresh), "a recent one is kept");
        assertTrue(Files.exists(agentsOwn), "a file exec did not name is never touched");
    }

    /** The output file is the only way back to its process, so a sweep that deletes it orphans the process for good. */
    @Test
    void theSweepKeepsTheStaleFileOfARunningProcessWhenLsofOutlastsItsTimeout(@TempDir Path dir) throws Exception {
        assumeListedByLsof();
        aStaleFileOfARunningProcessOutlivesASweepWith(lsofThatHangsAfter(dir, ""), "sleep 4785");
    }

    @Test
    void theSweepKeepsTheStaleFileOfARunningProcessWhenLsofDoesNotStart() throws Exception {
        assumeListedByLsof();
        aStaleFileOfARunningProcessOutlivesASweepWith(NO_LSOF, "sleep 4786");
    }

    private void aStaleFileOfARunningProcessOutlivesASweepWith(Path lsof, String command) throws IOException {
        execIn(1L, command + " & echo started");
        var entry = awaitListed(command);
        var output = Path.of(entry.outputFile());
        Files.setLastModifiedTime(output, FileTime.from(Instant.now().minus(Duration.ofDays(3))));

        withLsof(lsof, SHORT_TIMEOUT, () -> BackgroundProcesses.sweep(List.of(agent)));

        assertTrue(Files.exists(output), "a file lsof could not answer for is kept");
        assertEquals(List.of(entry), BackgroundProcesses.list(List.of(agent)), "its process is still listed");
        assertTrue(BackgroundProcesses.stop(agent, entry.pid()), "and can be stopped");
        awaitGone(command);
    }

    @Test
    void aSweepWithACutOffAnswerStopsAndEmptiesWhatItNamesAndLeavesDeletingToTheNext(@TempDir Path dir) throws Exception {
        assumeListedByLsof();
        execIn(1L, "sleep 4787 & echo started");
        var named = awaitListed("sleep 4787");
        var output = Path.of(named.outputFile());
        // Past the cap, sparse so it costs no disk.
        try (var raf = new RandomAccessFile(output.toFile(), "rw")) {
            raf.setLength(17L * 1024 * 1024);
        }
        var unheld = Files.writeString(output.resolveSibling(UUID.randomUUID() + ".log"), "old");
        Files.setLastModifiedTime(unheld, FileTime.from(Instant.now().minus(Duration.ofDays(3))));

        AppClock.runWith(Clock.fixed(named.started().plus(Duration.ofHours(25)), ZoneOffset.UTC),
                () -> withLsof(lsofThatHangsAfter(dir, holderLines(named)), PARTIAL_ANSWER_TIMEOUT,
                        () -> BackgroundProcesses.sweep(List.of(agent))));

        awaitGone("sleep 4787");
        assertEquals(0, Files.size(output), "a named file over the cap is emptied");
        assertTrue(Files.exists(unheld), "one the answer does not name may be held, so it is kept");

        BackgroundProcesses.sweep(List.of(agent));
        assertFalse(Files.exists(unheld), "the next whole answer shows that nothing holds it");
    }

    @Test
    void aStopWithACutOffAnswerStopsWhatItNamesAndWarnsOnceThatAProcessMayBeLeft(@TempDir Path dir) {
        assumeListedByLsof();
        var workspace = BackgroundProcesses.workspaceOf(AGENT);
        execIn(5003L, "sleep 4788 & echo started");
        var ofConversation = lsofThatHangsAfter(dir, holderLines(awaitListed("sleep 4788")));
        assertEquals(List.of(mayBeLeftRunning(workspace, "conversation")),
                warningsBeyondLsofs(() -> withLsof(ofConversation, PARTIAL_ANSWER_TIMEOUT,
                        () -> BackgroundProcesses.stopForConversations(List.of(workspace), List.of(5003L)))));
        awaitGone("sleep 4788");

        execIn(null, "sleep 4789 & echo started");
        var ofAgent = lsofThatHangsAfter(dir, holderLines(awaitListed("sleep 4789")));
        assertEquals(List.of(mayBeLeftRunning(workspace, "agent")),
                warningsBeyondLsofs(() -> withLsof(ofAgent, PARTIAL_ANSWER_TIMEOUT,
                        () -> BackgroundProcesses.stopAll(workspace))));
        awaitGone("sleep 4789");
    }

    @Test
    void aStopWarnsOnceThatAProcessMayBeLeftWhenLsofDoesNotStart() {
        assumeListedByLsof();
        var workspace = BackgroundProcesses.workspaceOf(AGENT);
        execIn(5004L, "sleep 4810 & echo started");
        awaitListed("sleep 4810");

        assertEquals(List.of(mayBeLeftRunning(workspace, "conversation")),
                warningsBeyondLsofs(() -> withLsof(NO_LSOF, SHORT_TIMEOUT,
                        () -> BackgroundProcesses.stopForConversations(List.of(workspace), List.of(5004L)))));
        assertEquals(List.of(mayBeLeftRunning(workspace, "agent")),
                warningsBeyondLsofs(() -> withLsof(NO_LSOF, SHORT_TIMEOUT,
                        () -> BackgroundProcesses.stopAll(workspace))));
        assertEquals(List.of(), warningsBeyondLsofs(() -> withLsof(NO_LSOF, SHORT_TIMEOUT,
                () -> BackgroundProcesses.stopForConversations(List.of(workspace), List.of(5005L)))),
                "a conversation no output file names left nothing running");
    }

    @Test
    void aStopWithAWholeAnswerWarnsOfNothing() {
        var workspace = BackgroundProcesses.workspaceOf(AGENT);
        execIn(5006L, "sleep 4811 & echo started");
        awaitListed("sleep 4811");

        assertEquals(List.of(), warnings(() -> {
            BackgroundProcesses.stopForConversations(List.of(workspace), List.of(5006L));
            BackgroundProcesses.stopAll(workspace);
        }));
        awaitGone("sleep 4811");
    }

    @Test
    void aFileSwappedInAfterTheHolderCheckIsNeverEmptied() throws Exception {
        execIn(1L, "sleep 4762 & echo started");
        var held = Path.of(awaitListed("sleep 4762").outputFile());
        // The sweep has already found this name held; then a file exec never created takes it, with one link.
        var victim = Files.createTempFile(AgentService.workspacePath(AGENT), "exec-swapped", ".bin");
        try (var raf = new RandomAccessFile(victim.toFile(), "rw")) {
            raf.setLength(17L * 1024 * 1024);
        }
        Files.move(victim, held, StandardCopyOption.REPLACE_EXISTING);
        var bound = BackgroundProcesses.class.getDeclaredMethod("boundOutputFiles", Path.class, Set.class, Instant.class);
        bound.setAccessible(true);

        bound.invoke(null, BackgroundProcesses.workspaceOf(AGENT), Set.of(held.getFileName()),
                Instant.now().minus(Duration.ofDays(1)));

        assertEquals(17L * 1024 * 1024, Files.size(held), "only a file exec recorded is emptied");
    }

    @Test
    void aHardlinkPlantedInTheOutputFolderNamesNoHolder() throws Exception {
        var workspace = AgentService.workspacePath(AGENT);
        var dir = workspace.resolve(".exec");
        Files.createDirectories(dir);
        // Past the size cap, sparse, on the workspace's own volume so it can be hardlinked, and held by a process
        // that is not one of the agent's, even on the descriptor exec uses: lsof matches a file by inode, so a
        // link would otherwise report that process. Only a file exec created is recorded.
        var target = Files.createTempFile(workspace, "exec-victim", ".bin");
        try (var raf = new RandomAccessFile(target.toFile(), "rw")) {
            raf.setLength(17L * 1024 * 1024);
        }
        var holder = new ProcessBuilder("/bin/sh", "-c", "exec 4<\"$1\"; exec sleep 4759", "sh", target.toString())
                .start();
        var link = Files.createLink(dir.resolve("c1-" + UUID.randomUUID() + ".log"), target);
        try {
            awaitRunning("sleep 4759");

            assertTrue(BackgroundProcesses.list(List.of(agent)).stream().noneMatch(e -> e.command().endsWith("sleep 4759")),
                    "a process holding a planted hardlink is not listed");
            assertFalse(BackgroundProcesses.stop(agent, holder.pid()), "nor can it be stopped");
            AppClock.runWith(Clock.fixed(Instant.now().plus(Duration.ofHours(25)), ZoneOffset.UTC),
                    () -> BackgroundProcesses.sweep(List.of(agent)));
            assertEquals(17L * 1024 * 1024, Files.size(target), "the linked file is never emptied");
            assertEquals(1, sleepers("sleep 4759").size(), "the process outlives the sweep");
        } finally {
            holder.destroyForcibly();
            Files.deleteIfExists(link);
            Files.deleteIfExists(target);
        }
    }

    @Test
    void aFileMovedIntoTheOutputFolderNamesNoHolder() throws Exception {
        var workspace = AgentService.workspacePath(AGENT);
        var dir = workspace.resolve(".exec");
        Files.createDirectories(dir);
        // A moved file has one link and a name that fits; what tells it apart is that exec never created it.
        var victim = Files.createTempFile(workspace, "exec-moved", ".bin");
        var holder = new ProcessBuilder("/bin/sh", "-c", "exec 4<\"$1\"; exec sleep 4761", "sh", victim.toString())
                .start();
        awaitRunning("sleep 4761");
        var moved = Files.move(victim, dir.resolve("c1-" + UUID.randomUUID() + ".log"));
        try {
            assertTrue(BackgroundProcesses.list(List.of(agent)).stream().noneMatch(e -> e.command().endsWith("sleep 4761")),
                    "a process holding a moved-in file is not listed");
            assertFalse(BackgroundProcesses.stop(agent, holder.pid()), "nor can it be stopped");
        } finally {
            holder.destroyForcibly();
            Files.deleteIfExists(moved);
        }
    }

    @Test
    void aRecordWhoseFileIsGoneNamesNoHolderForTheFileGivenItsInode() throws Exception {
        var workspace = AgentService.workspacePath(AGENT);
        var dir = workspace.resolve(".exec");
        Files.createDirectories(dir);
        var victim = Files.createTempFile(workspace, "exec-reused", ".bin");
        // Moving the recorded file off its name leaves the record ext4 leaves when it gives a deleted file's inode to a new one.
        BackgroundProcesses.recordOutputFile(victim);
        var holder = new ProcessBuilder("/bin/sh", "-c", "exec 4<\"$1\"; exec sleep 4763", "sh", victim.toString())
                .start();
        awaitRunning("sleep 4763");
        var moved = Files.move(victim, dir.resolve("c1-" + UUID.randomUUID() + ".log"));
        try {
            assertTrue(BackgroundProcesses.list(List.of(agent)).stream().noneMatch(e -> e.command().endsWith("sleep 4763")),
                    "a record counts only while its own name holds the inode");
            assertFalse(BackgroundProcesses.stop(agent, holder.pid()), "nor can it be stopped");
        } finally {
            holder.destroyForcibly();
            Files.deleteIfExists(moved);
        }
    }

    @Test
    void anAgentHardlinkingItsOwnOutputFileStaysListedAndStoppable() throws Exception {
        execIn(1L, "sleep 4760 & echo started");
        var entry = awaitListed("sleep 4760");
        var dir = Path.of(entry.outputFile()).getParent();
        // The link is the agent's attempt to hide its server; the file is exec's and its process holds it on fd 4.
        var link = Files.createLink(dir.resolve("c1-" + UUID.randomUUID() + ".log"), Path.of(entry.outputFile()));
        try {
            assertTrue(Files.readString(Play.applicationPath.toPath().resolve("data/exec-outputs-test-" + TestJvm.number()))
                    .contains(entry.outputFile()), "the record under data/ names the file exec created");
            assertTrue(BackgroundProcesses.list(List.of(agent)).stream().anyMatch(e -> e.pid() == entry.pid()),
                    "a second link to its own file hides nothing");
            assertTrue(BackgroundProcesses.stop(agent, entry.pid()), "and it can still be stopped");
            awaitGone("sleep 4760");
        } finally {
            Files.deleteIfExists(link);
        }
    }

    @Test
    void deletingTheAgentStopsWhatItsCommandsLeftRunning() {
        execIn(1L, "sleep 4758 & echo started");
        awaitListed("sleep 4758");
        AgentService.delete(agent);
        awaitGone("sleep 4758");
    }

    @Test
    void deletingTheAgentStopsWhatItsConversationsHandOffChildLeftRunningInTheCalleesWorkspace() {
        var callee = AgentService.create(CALLEE, "openrouter", "gpt-4.1");
        var handOff = conversation(callee, conversation(agent, null));
        var calleesOwn = conversation(callee, null);
        execIn(callee, handOff.id, "sleep 4764 & echo started");
        execIn(callee, calleesOwn.id, "sleep 4765 & echo started");
        awaitListed(callee, "sleep 4764");
        awaitListed(callee, "sleep 4765");

        AgentService.delete(agent);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        awaitGone("sleep 4764");
        assertEquals(1, sleepers("sleep 4765").size(), "the callee's own conversation's process keeps running");
    }

    @Test
    void anAgentDeleteThatRollsBackLeavesItsHandOffChildsProcessRunning() {
        var callee = AgentService.create(CALLEE, "openrouter", "gpt-4.1");
        var handOff = conversation(callee, conversation(agent, null));
        execIn(callee, handOff.id, "sleep 4766 & echo started");
        awaitListed(callee, "sleep 4766");

        AgentService.delete(agent);
        JPA.em().getTransaction().rollback();
        JPA.em().getTransaction().begin();

        assertEquals(1, sleepers("sleep 4766").size(), "the hand-off child is still there, so its process keeps running");
    }

    /** Without a conversation in its name, an output file there does not tell whose command holds it. */
    @Test
    void deletingAnAgentLinkedToAnothersWorkspaceStopsOnlyWhatItsOwnConversationsLeftRunningThere() throws Exception {
        var callee = AgentService.create(CALLEE, "openrouter", "gpt-4.1");
        var own = conversation(agent, null);
        execIn(callee, own.id, "sleep 4767 & echo started");
        execIn(callee, conversation(callee, null).id, "sleep 4768 & echo started");
        execIn(callee, null, "sleep 4769 & echo started");
        for (var command : List.of("sleep 4767", "sleep 4768", "sleep 4769")) awaitListed(callee, command);
        linkWorkspaceTo(AgentService.workspacePath(CALLEE));

        AgentService.delete(agent);

        awaitGone("sleep 4767");
        assertEquals(1, sleepers("sleep 4768").size(), "the other agent's conversation's process keeps running");
        assertEquals(1, sleepers("sleep 4769").size(), "so does its process outside a conversation");
    }

    @Test
    void deletingAnAgentLinkedToAnOrdinaryFolderStopsWhatItsCommandsLeftRunningThere() throws Exception {
        var folder = Files.createDirectories(AgentService.workspaceRoot().toRealPath().resolve("bg-process-folder"));
        try {
            linkWorkspaceTo(folder);
            execIn(1L, "sleep 4770 & echo started");
            execIn(null, "sleep 4775 & echo started");
            awaitListed("sleep 4770");
            awaitListed("sleep 4775");

            AgentService.delete(agent);

            awaitGone("sleep 4770");
            awaitGone("sleep 4775");
        } finally {
            deleteDir(folder);
        }
    }

    @Test
    void deletingAnAgentStopsNothingOfOneWhoseNameDiffersInLetterCaseAlone() {
        var twin = AgentService.create(TWIN, "openrouter", "gpt-4.1");
        execIn(conversation(agent, null).id, "sleep 4782 & echo started");
        execIn(twin, conversation(twin, null).id, "sleep 4783 & echo started");
        execIn(twin, null, "sleep 4784 & echo started");
        awaitListed("sleep 4782");
        for (var command : List.of("sleep 4783", "sleep 4784")) awaitListed(twin, command);

        AgentService.delete(agent);

        awaitGone("sleep 4782");
        assertEquals(1, sleepers("sleep 4783").size(), "the other agent's conversation's process keeps running");
        assertEquals(1, sleepers("sleep 4784").size(), "so does its process outside a conversation");
    }

    /** The other agent is the one that works behind a link, so this one's folder goes with every command in it. */
    @Test
    void deletingAnAgentAnotherIsLinkedToStopsEverythingLeftRunningInItsFolder() throws Exception {
        var linked = AgentService.create(CALLEE, "openrouter", "gpt-4.1");
        execIn(conversation(linked, null).id, "sleep 4779 & echo started");
        execIn(null, "sleep 4780 & echo started");
        for (var command : List.of("sleep 4779", "sleep 4780")) awaitListed(command);
        linkWorkspaceTo(CALLEE, AgentService.workspacePath(AGENT));

        AgentService.delete(agent);

        awaitGone("sleep 4779");
        awaitGone("sleep 4780");
    }

    /** A subagent works in its root's workspace, where only what its own conversations started is its to stop. */
    @Test
    void deletingASubagentStopsWhatItLeftRunningAndNothingOfItsRoots() {
        var subagent = new Agent();
        subagent.name = "bg-process-sub";
        subagent.modelProvider = "openrouter";
        subagent.modelId = "gpt-4.1";
        subagent.parentAgent = agent;
        subagent.save();
        execIn(subagent, conversation(subagent, null).id, "sleep 4776 & echo started");
        execIn(conversation(agent, null).id, "sleep 4777 & echo started");
        execIn(null, "sleep 4778 & echo started");
        for (var command : List.of("sleep 4776", "sleep 4777", "sleep 4778")) awaitListed(command);

        AgentService.delete(subagent);

        awaitGone("sleep 4776");
        assertEquals(1, sleepers("sleep 4777").size(), "its root's conversation's process keeps running");
        assertEquals(1, sleepers("sleep 4778").size(), "so does its root's outside a conversation");
    }

    @Test
    void linksPlantedInTheOutputFolderAreNeverFollowed() throws Exception {
        var dir = AgentService.workspacePath(AGENT).resolve(".exec");
        Files.createDirectories(dir);
        var stale = FileTime.from(Instant.now().minus(Duration.ofDays(3)));
        // Past the size cap, sparse so it costs no disk.
        var target = Files.createTempFile("exec-target", ".bin");
        try (var raf = new RandomAccessFile(target.toFile(), "rw")) {
            raf.write("marker".getBytes(StandardCharsets.UTF_8));
            raf.setLength(17L * 1024 * 1024);
        }
        var symlink = Files.createSymbolicLink(dir.resolve(UUID.randomUUID() + ".log"), target);
        Files.getFileAttributeView(symlink, BasicFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS).setTimes(stale, null, null);
        try {
            BackgroundProcesses.sweep(List.of(agent));
            assertEquals(17L * 1024 * 1024, Files.size(target), "the linked file is never emptied");
            try (var in = Files.newInputStream(target)) {
                assertEquals("marker", new String(in.readNBytes(6), StandardCharsets.UTF_8));
            }
        } finally {
            Files.deleteIfExists(symlink);
            Files.deleteIfExists(target);
        }
    }

    @Test
    void aServerIsListedWithTheAddressItListensOn() throws Exception {
        int port = TestPorts.freeNonEphemeral();
        var text = execIn(1L, "python3 -m http.server %d --bind 127.0.0.1 & echo started".formatted(port));
        Assumptions.assumeTrue(text.contains("started"), "python3 is not on this host: " + text);
        var server = "http.server %d --bind 127.0.0.1".formatted(port);
        try {
            AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("127.0.0.1:" + port),
                    BackgroundProcesses.list(List.of(agent)).stream()
                            .filter(e -> e.command().endsWith(server)).findFirst()
                            .map(BackgroundProcesses.Entry::listening).orElseGet(List::of)));
        } finally {
            sleepers(server).forEach(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    void procNetTcpListeningSocketsAreReadWithTheirAddresses() {
        var v4 = List.of(
                "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode",
                "   0: 0100007F:2310 00000000:0000 0A 00000000:00000000 00:00000000 00000000   501        0 111 1",
                "   1: 00000000:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000   501        0 222 1",
                "   2: 0100007F:2310 0100007F:C350 01 00000000:00000000 00:00000000 00000000   501        0 333 1");
        assertEquals(Map.of("111", "127.0.0.1:8976", "222", "*:8080"),
                BackgroundProcesses.listeningSockets(v4));
        var v6 = List.of(
                "   0: 00000000000000000000000001000000:2328 00000000000000000000000000000000:0000 0A 00000000:00000000"
                        + " 00:00000000 00000000   501        0 444 1",
                "   1: 00000000000000000000000000000000:0050 00000000000000000000000000000000:0000 0A 00000000:00000000"
                        + " 00:00000000 00000000   501        0 555 1");
        assertEquals(Map.of("444", "[0:0:0:0:0:0:0:1]:9000", "555", "*:80"),
                BackgroundProcesses.listeningSockets(v6));
    }

    private static void assumeListedByLsof() {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux"),
                "Linux lists from /proc");
    }

    private static void withLsof(Path lsof, Duration timeout, Runnable body) {
        BackgroundProcesses.callWithLsofForTest(lsof, timeout, () -> {
            body.run();
            return null;
        });
    }

    /** An lsof that prints {@code answer} and then outlasts any timeout here. */
    private static Path lsofThatHangsAfter(Path dir, String answer) {
        return assertDoesNotThrow(() -> {
            var lsof = Files.writeString(dir.resolve("lsof-" + UUID.randomUUID()),
                    "#!/bin/sh\nprintf '%s' '" + answer + "'\nexec sleep 30\n");
            return Files.setPosixFilePermissions(lsof, PosixFilePermissions.fromString("rwx------"));
        });
    }

    /** lsof's field output for the process and output file of {@code entry}. */
    private static String holderLines(BackgroundProcesses.Entry entry) {
        return "p" + entry.pid() + "\nf" + BackgroundProcesses.HELD_FD + "\nn" + entry.outputFile() + "\n";
    }

    private static String mayBeLeftRunning(Path workspace, String deleted) {
        return "A background process may have been left running in %s: its %s was deleted, but lsof could not list every process there"
                .formatted(workspace, deleted);
    }

    private static List<String> warnings(Runnable body) {
        return EventLogger.captureForTest(body).stream()
                .filter(e -> "WARN".equals(e.level())).map(EventLogger.Captured::message).toList();
    }

    /** What {@code body} warns of, less the line lsof's own failure logs. */
    private static List<String> warningsBeyondLsofs(Runnable body) {
        return warnings(body).stream()
                .filter(m -> !m.startsWith("lsof did not finish") && !m.startsWith("Could not run lsof")).toList();
    }

    /** Puts a link to {@code folder} in place of the agent's workspace. */
    private void linkWorkspaceTo(Path folder) throws IOException {
        linkWorkspaceTo(AGENT, folder);
    }

    private void linkWorkspaceTo(String name, Path folder) throws IOException {
        var workspace = AgentService.workspacePath(name);
        deleteDir(workspace);
        Files.createSymbolicLink(workspace, folder);
    }

    private String execIn(Long conversationId, String command) {
        return execIn(agent, conversationId, command);
    }

    private String execIn(Agent owner, Long conversationId, String command) {
        var json = new JsonObject();
        json.addProperty("command", command);
        return ShellExecTool.callWithSentinelGraceForTest(LEFT_RUNNING_GRACE,
                () -> ToolContext.withScope(conversationId, null, () -> tool.execute(json.toString(), owner)));
    }

    private BackgroundProcesses.Entry awaitListed(String command) {
        return awaitListed(agent, command);
    }

    private static BackgroundProcesses.Entry awaitListed(Agent owner, String command) {
        var listed = new AtomicReference<BackgroundProcesses.Entry>();
        AwaitFixture.await().untilAsserted(() -> {
            var entries = BackgroundProcesses.list(List.of(owner));
            var found = entries.stream().filter(e -> e.command().endsWith(command)).findFirst();
            assertTrue(found.isPresent(), () -> command + " was never listed: " + entries);
            listed.set(found.orElseThrow());
        });
        return listed.get();
    }

    /** {@code owner}'s conversation, an agent_spawn hand-off's child of {@code parent} when one is given. */
    private static Conversation conversation(Agent owner, Conversation parent) {
        var conversation = new Conversation();
        conversation.agent = owner;
        conversation.channelType = "web";
        conversation.peerId = "admin";
        conversation.parentConversation = parent;
        conversation.save();
        return conversation;
    }

    private static ProcessHandle startedByAShellThatEnded(String command) throws Exception {
        var shell = new ProcessBuilder("/bin/sh", "-c", command + " > /dev/null 2>&1 & echo $!").start();
        try (var out = shell.inputReader()) {
            var process = ProcessHandle.of(Long.parseLong(out.readLine())).orElseThrow();
            shell.waitFor();
            return process;
        }
    }

    private static void awaitGone(String command) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(), sleepers(command), command + " was stopped"));
    }

    private static void awaitRunning(String command) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(1, sleepers(command).size(), command + " is running"));
    }

    private static List<ProcessHandle> sleepers(String... commands) {
        return ProcessHandle.allProcesses()
                .filter(ProcessHandle::isAlive)
                .filter(h -> h.info().commandLine()
                        .filter(c -> Arrays.stream(commands).anyMatch(c::endsWith)).isPresent())
                .toList();
    }

    private static void deleteDir(Path dir) {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException _) {}
            });
        } catch (IOException _) {}
    }
}
