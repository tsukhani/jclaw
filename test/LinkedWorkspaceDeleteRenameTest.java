import agents.ToolContext;
import agents.ToolImages;
import models.Agent;
import models.Conversation;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.Play;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import services.WorkspaceFiles;
import utils.AppClock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1609: an agent whose workspace is a link is deleted and renamed by its link alone, wherever that leads, and one whose
 * workspace is a real folder with the folder. Each test compares every file under a workspaces folder of its own, and
 * beside it, with what was there before.
 */
class LinkedWorkspaceDeleteRenameTest extends FunctionalTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";
    private static final String LINKED = "jf1609-linked";
    private static final String OTHER = "jf1609-other";
    private static final String RENAMED = "jf1609-renamed";

    private String savedRoot;
    /** Holds the workspaces folder and what lies beside it. */
    private Path base;
    private Path workspaces;

    /** Where the workspace of {@link #LINKED} leads. */
    enum Target {
        ANOTHER_AGENTS_WORKSPACE, THE_MAIN_AGENTS_WORKSPACE, A_FOLDER_IN_ANOTHER_AGENTS_WORKSPACE, AN_ORDINARY_FOLDER,
        THE_WORKSPACES_FOLDER, A_RELATIVE_PATH, ANOTHER_AGENTS_LINK, A_FOLDER_OUTSIDE_THE_WORKSPACES_FOLDER, NOWHERE
    }

    @BeforeEach
    void setup() throws IOException {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
        savedRoot = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        base = Files.createDirectories(AgentService.workspaceRoot().toAbsolutePath().resolve("jf1609-" + UUID.randomUUID()))
                .toRealPath();
        workspaces = Files.createDirectories(base.resolve("workspace"));
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());
    }

    @AfterEach
    void putBack() throws IOException {
        // The next class in this JVM lists every agent's workspace, and one of these has a name that leads out of the folder.
        Fixtures.deleteDatabase();
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedRoot);
        deleteTree(base);
    }

    // --- a workspace that is a link ---

    @ParameterizedTest
    @EnumSource(Target.class)
    void deletingAnAgentWhoseWorkspaceIsALinkRemovesTheLinkAndNothingElse(Target target) throws IOException {
        var agent = linked(target);
        var expected = filesUnder(base);
        assertNotNull(expected.remove("workspace/" + LINKED), "the link is there");

        var response = DELETE("/api/agents/" + agent.id);

        assertIsOk(response);
        assertEquals("{\"status\":\"ok\"}", getContent(response));
        assertNull(Tx.run(() -> Agent.findByName(LINKED)));
        assertEquals(expected, filesUnder(base));
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void renamingAnAgentWhoseWorkspaceIsALinkMovesTheLinkAndNothingElse(Target target) throws IOException {
        var agent = linked(target);
        var expected = filesUnder(base);
        expected.put("workspace/" + RENAMED, expected.remove("workspace/" + LINKED));

        var response = rename(agent, RENAMED);

        assertIsOk(response);
        assertEquals(RENAMED, Tx.run(() -> Agent.<Agent>findById(agent.id).name));
        assertEquals(expected, filesUnder(base));
    }

    @Test
    void aRenamedAgentStillWorksInTheFolderItsRelativeLinkLeadsTo() throws IOException {
        var agent = linked(Target.A_RELATIVE_PATH);

        assertIsOk(rename(agent, RENAMED));

        assertEquals(workspaces.resolve("shared/deep"), AgentService.workspacePath(RENAMED));
    }

    private Agent linked(Target target) throws IOException {
        var agent = agent(LINKED);
        var other = Files.createDirectories(holdingAKey(agent(OTHER)).resolve("notes"));
        Files.writeString(other.resolve("key.txt"), "kept");
        var main = Files.createDirectories(workspaces.resolve(Agent.MAIN_AGENT_NAME));
        Files.writeString(main.resolve("key.txt"), "kept");
        var ordinary = Files.createDirectories(workspaces.resolve("shared/deep"));
        Files.writeString(ordinary.resolve("key.txt"), "kept");
        var outside = Files.createDirectories(base.resolve("outside"));
        Files.writeString(outside.resolve("key.txt"), "kept");
        link(LINKED, switch (target) {
            case ANOTHER_AGENTS_WORKSPACE -> workspaces.resolve(OTHER);
            case THE_MAIN_AGENTS_WORKSPACE -> main;
            case A_FOLDER_IN_ANOTHER_AGENTS_WORKSPACE -> other;
            case AN_ORDINARY_FOLDER -> ordinary;
            case THE_WORKSPACES_FOLDER -> workspaces;
            case A_RELATIVE_PATH -> Path.of("shared/deep");
            case ANOTHER_AGENTS_LINK -> {
                agent("jf1609-third");
                yield link("jf1609-third", workspaces.resolve(OTHER));
            }
            case A_FOLDER_OUTSIDE_THE_WORKSPACES_FOLDER -> outside;
            case NOWHERE -> workspaces.resolve("gone");
        });
        return agent;
    }

    /** The images and attachments of its turns lie in the folder the link leads to, which stays as it is. */
    @Test
    void whatTheDeletedAgentsConversationsAndTasksSavedBehindItsLinkStays() throws IOException {
        agent(OTHER);
        var agent = linkedTo(LINKED, workspaces.resolve(OTHER));
        var conversation = conversation(agent, null);
        var run = taskRun(agent);
        // Its turns save nothing through such a link now (JF-1568), so what one saved before is put there directly.
        savedImage(OTHER, conversation, null);
        savedImage(OTHER, null, run);
        var attachments = Files.createDirectories(workspaces.resolve(OTHER).resolve("attachments/" + conversation));
        Files.writeString(attachments.resolve("photo.txt"), "kept");
        var expected = filesUnder(base);
        expected.remove("workspace/" + LINKED);

        assertIsOk(DELETE("/api/agents/" + agent.id));

        assertEquals(0L, (long) Tx.run(() -> Conversation.count("id = ?1", conversation)));
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", run)));
        assertEquals(expected, filesUnder(base));
    }

    /** Another agent's conversation the delete takes is that agent's own, so its images go from its workspace. */
    @Test
    void theImagesOfAConversationALinkedAgentHandedOverGo() throws IOException {
        var other = agent(OTHER);
        var agent = linkedTo(LINKED, workspaces.resolve(OTHER));
        var own = savedImage(OTHER, conversation(agent, null), null);
        var handedOver = savedImage(OTHER, conversation(other, conversation(agent, null)), null);
        var kept = savedImage(OTHER, conversation(other, null), null);

        assertIsOk(DELETE("/api/agents/" + agent.id));

        assertTrue(Files.exists(own));
        assertFalse(Files.exists(handedOver));
        assertTrue(Files.exists(kept));
    }

    /** Its root's workspace stays, link and all, so only what its own conversations saved there goes. */
    @Test
    void deletingASubagentOfALinkedAgentLeavesTheLink() throws IOException {
        var root = linked(Target.AN_ORDINARY_FOLDER);
        var subagent = Tx.run(() -> {
            var child = new Agent();
            child.name = "jf1609-sub";
            child.modelProvider = "openrouter";
            child.modelId = "gpt-4.1";
            child.parentAgent = Agent.findById(root.id);
            child.save();
            return child;
        });
        var kept = savedImage(LINKED, conversation(root, null), null);
        var before = filesUnder(base);
        var gone = savedImage(subagent.name, conversation(subagent, null), null);
        assertEquals(kept.getParent(), gone.getParent(), "a subagent saves in its root's workspace");

        assertIsOk(DELETE("/api/agents/" + subagent.id));

        assertEquals(before, filesUnder(base));
    }

    @Test
    void theLogNamesTheFolderADeletedAgentsLinkLedTo() throws IOException {
        agent(OTHER);
        for (var agent : List.of(linkedTo("jf1609-a", workspaces.resolve(OTHER)), linkedTo("jf1609-b", Path.of(OTHER)))) {
            var removed = "INFO Removed %s, the link that was the workspace of deleted agent %s. "
                    + "The folder it led to, %s, was left as it is";
            assertEquals(List.of(removed.formatted(workspaces.resolve(agent.name), agent.name, workspaces.resolve(OTHER)),
                    "INFO Agent deleted"), loggedDeleting(agent));
        }
    }

    @Test
    void theLogSaysThatADeletedAgentsLinkLedNowhere() throws IOException {
        var agent = linkedTo(LINKED, workspaces.resolve("gone"));

        assertEquals(List.of("INFO Removed %s, the link that was the workspace of deleted agent %s. It led nowhere"
                .formatted(workspaces.resolve(LINKED), LINKED), "INFO Agent deleted"), loggedDeleting(agent));
    }

    @Test
    void aDeleteThatRollsBackKeepsTheLink() throws IOException {
        var agent = linked(Target.ANOTHER_AGENTS_WORKSPACE);
        var before = filesUnder(base);

        assertRollsBack(() -> AgentService.delete(Agent.findById(agent.id)));

        assertNotNull(Tx.run(() -> Agent.findByName(LINKED)));
        assertEquals(before, filesUnder(base));
    }

    @ParameterizedTest
    @EnumSource(value = Target.class, names = {"ANOTHER_AGENTS_WORKSPACE", "A_RELATIVE_PATH", "NOWHERE"})
    void aRenameThatRollsBackPutsTheLinkBack(Target target) throws IOException {
        var agent = linked(target);
        var before = filesUnder(base);

        assertRollsBack(() -> rename(Agent.findById(agent.id)));

        assertNotNull(Tx.run(() -> Agent.findByName(LINKED)));
        assertEquals(before, filesUnder(base));
    }

    /** The caller gets its own error, and the log says where the workspace is. */
    @Test
    void aRenameThatCannotPutTheLinkBackLogsWhereItIs() throws IOException {
        var agent = linked(Target.ANOTHER_AGENTS_WORKSPACE);
        var link = workspaces.resolve(LINKED);

        var logged = EventLogger.captureForTest(() -> assertRollsBack(() -> {
            rename(Agent.findById(agent.id));
            assertDoesNotThrow(() -> Files.createDirectory(link));
        }));

        assertEquals(List.of("A rename was rolled back, and the agent's workspace could not be moved back from %s to %s: %s"
                        .formatted(workspaces.resolve(RENAMED), link, link)),
                logged.stream().filter(event -> "ERROR".equals(event.level())).map(EventLogger.Captured::message).toList());
        assertEquals(workspaces.resolve(OTHER), Files.readSymbolicLink(workspaces.resolve(RENAMED)));
    }

    /** The name is taken by whatever is there, and the agent's own link stays where it was. */
    @Test
    void anAgentIsNotRenamedToANameWhereALinkIs() throws IOException {
        for (var left : List.of(workspaces.resolve("gone"), workspaces.resolve(OTHER), base)) {
            var agent = linked(Target.AN_ORDINARY_FOLDER);
            link(RENAMED, left);
            var before = filesUnder(base);

            var refused = assertThrows(IllegalStateException.class,
                    () -> Tx.run(() -> rename(Agent.findById(agent.id))));

            assertEquals("workspace target already exists: " + workspaces.resolve(RENAMED), refused.getMessage());
            assertEquals(LINKED, Tx.run(() -> Agent.<Agent>findById(agent.id).name));
            assertEquals(before, filesUnder(base), left.toString());
            Tx.run(() -> List.of(LINKED, OTHER).forEach(name -> AgentService.delete(Agent.findByName(name))));
            Files.delete(workspaces.resolve(RENAMED));
        }
    }

    /** A command can put a link at the agent's name, or rename what is there, while a delete or a rename reads it. */
    @Test
    void whatIsPutAtTheAgentsNameMeanwhileNeverMakesADeleteOrARenameActElsewhere() throws Exception {
        agent(OTHER);
        agent(LINKED);
        var entry = workspaces.resolve(LINKED);
        var folder = workspaces.resolve("folder-aside");
        var link = link("link-aside", workspaces.resolve(OTHER));
        var workspaceEntry = WorkspaceFiles.class.getDeclaredMethod("workspaceEntry", String.class);
        workspaceEntry.setAccessible(true);
        var swaps = new AtomicInteger();
        var stop = new AtomicBoolean();
        var swapping = new FutureTask<Void>(() -> {
            while (!stop.get()) {
                Files.move(entry, folder);
                Files.move(link, entry);
                swaps.incrementAndGet();
                Files.move(entry, link);
                Files.move(folder, entry);
            }
            return null;
        });

        Thread.ofPlatform().start(swapping);
        try {
            AwaitFixture.await().untilAsserted(() -> assertNotEquals(0, swaps.get()));
            var before = swaps.get();
            var taken = Tx.run(() -> IntStream.range(0, 5_000)
                    .mapToObj(_ -> assertDoesNotThrow(() -> workspaceEntry.invoke(null, LINKED)))
                    .collect(Collectors.toUnmodifiableSet()));

            assertEquals(Set.of(entry), taken);
            assertNotEquals(before, swaps.get(), "no link was put there meanwhile");
        } finally {
            stop.set(true);
            swapping.get(30, TimeUnit.SECONDS);
        }
    }

    // --- after the link is gone ---

    @Test
    void aNewAgentAtADeletedOnesNameGetsAFolderOfItsOwn() throws IOException {
        var agent = linked(Target.ANOTHER_AGENTS_WORKSPACE);
        assertIsOk(DELETE("/api/agents/" + agent.id));
        var before = filesUnder(workspaces.resolve(OTHER));

        assertIsOk(create(LINKED));

        assertTrue(Files.isDirectory(workspaces.resolve(LINKED), LinkOption.NOFOLLOW_LINKS));
        assertEquals(List.of("", "AGENT.md", "BOOTSTRAP.md", "IDENTITY.md", "SOUL.md", "USER.md", "skills"),
                List.copyOf(filesUnder(workspaces.resolve(LINKED)).keySet()));
        assertEquals(before, filesUnder(workspaces.resolve(OTHER)));
    }

    /** A link someone put there is not JClaw's to replace. */
    @Test
    void noAgentIsCreatedAtANameWhereALinkLeadsNowhere() throws IOException {
        link(LINKED, workspaces.resolve("gone"));
        var before = filesUnder(base);

        var refused = assertThrows(SecurityException.class, () -> agent(LINKED));

        assertEquals("Agent name '" + LINKED + "' resolves outside the workspace root", refused.getMessage());
        assertNull(Tx.run(() -> Agent.findByName(LINKED)));
        assertEquals(before, filesUnder(base));
    }

    /** The commit frees the name, so a create can take it, and the link there, before the delete's removal runs. */
    @Test
    void aNewAgentThatTookTheNameBeforeTheRemovalKeepsTheLink() throws IOException {
        var agent = linked(Target.AN_ORDINARY_FOLDER);

        Tx.run(() -> {
            // Registered first, so it runs between the delete's commit and the removal.
            Tx.afterCommit(() -> Tx.inOwnTransaction(() -> AgentService.create(LINKED, "openrouter", "gpt-4.1")));
            AgentService.delete(Agent.findById(agent.id));
        });

        assertNotEquals(agent.id, Tx.run(() -> Agent.findByName(LINKED).id));
        assertEquals(workspaces.resolve("shared/deep"), Files.readSymbolicLink(workspaces.resolve(LINKED)));
    }

    /** As Delete All sends them: one request for each agent, in either order. */
    @Test
    void anAgentAndTheOneItsLinkLeadsToAreBothDeletedInEitherOrder() throws IOException {
        for (var otherFirst : List.of(false, true)) {
            agent(OTHER);
            var agent = linkedTo(LINKED, workspaces.resolve(OTHER));
            var other = Tx.run(() -> Agent.findByName(OTHER));

            for (var id : otherFirst ? List.of(other.id, agent.id) : List.of(agent.id, other.id)) {
                assertIsOk(DELETE("/api/agents/" + id));
            }

            assertEquals(List.of(""), List.copyOf(filesUnder(workspaces).keySet()));
        }
    }

    /** Its conversation handed work to an agent whose workspace cannot be reached. */
    @Test
    void anAgentIsDeletedWhereItsHandOffRanInAWorkspaceWhoseLinkLeadsNowhere() throws IOException {
        var agent = agent(LINKED);
        var callee = linkedTo(OTHER, workspaces.resolve("gone"));
        var handOff = conversation(callee, conversation(agent, null));

        assertIsOk(DELETE("/api/agents/" + agent.id));

        assertEquals(0L, (long) Tx.run(() -> Conversation.count("id = ?1", handOff)));
        assertEquals(List.of("", OTHER), List.copyOf(filesUnder(workspaces).keySet()));
    }

    /** No name the API takes, but a row can hold one. */
    @ParameterizedTest
    @ValueSource(strings = {"../outside", "..", ".", "shared/..", "shared/../../outside"})
    void anAgentWhoseNameLeadsOutOfTheWorkspacesFolderIsNeitherRenamedNorDeleted(String name) throws IOException {
        var agent = linked(Target.AN_ORDINARY_FOLDER);
        Tx.run(() -> {
            var row = Agent.<Agent>findById(agent.id);
            row.name = name;
            row.save();
        });
        var before = filesUnder(base);

        for (Consumer<Agent> change : List.<Consumer<Agent>>of(AgentService::delete, LinkedWorkspaceDeleteRenameTest::rename)) {
            var refused = assertThrows(SecurityException.class,
                    () -> Tx.run(() -> change.accept(Agent.findById(agent.id))));
            assertEquals("Agent name '" + name + "' resolves outside the workspace root", refused.getMessage());
        }

        assertEquals(name, Tx.run(() -> Agent.<Agent>findById(agent.id).name));
        assertEquals(before, filesUnder(base));
    }

    // --- a workspace that is a real folder ---

    @Test
    void deletingAnAgentWhoseWorkspaceIsAFolderDeletesItsFiles() throws IOException {
        var agent = agent(LINKED);
        var workspace = holdingAKey(agent);
        // A link in the workspace goes with it, and what that leads to stays.
        var outside = Files.createDirectories(base.resolve("outside"));
        Files.writeString(outside.resolve("key.txt"), "kept");
        Files.createSymbolicLink(workspace.resolve("inner"), outside);

        assertIsOk(DELETE("/api/agents/" + agent.id));

        assertEquals(List.of(""), List.copyOf(filesUnder(workspaces).keySet()));
        assertEquals("kept", Files.readString(outside.resolve("key.txt")));
    }

    @Test
    void renamingAnAgentWhoseWorkspaceIsAFolderMovesItsFiles() throws IOException {
        var agent = agent(LINKED);
        var before = filesUnder(holdingAKey(agent));

        assertIsOk(rename(agent, RENAMED));

        assertEquals(before, filesUnder(workspaces.resolve(RENAMED)));
        assertFalse(Files.exists(workspaces.resolve(LINKED), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void aRenameThatRollsBackPutsTheFolderBack() throws IOException {
        var agent = agent(LINKED);
        holdingAKey(agent);
        var before = filesUnder(base);

        assertRollsBack(() -> rename(Agent.findById(agent.id)));

        assertEquals(LINKED, Tx.run(() -> Agent.<Agent>findById(agent.id).name));
        assertEquals(before, filesUnder(base));
    }

    /** macOS opens a name in another letter case too, which makes the folder no link. */
    @Test
    void aFolderWhoseNameIsInAnotherLetterCaseGoesWithItsFiles() throws IOException {
        assumeTrue(ignoresLetterCase(), "this file system tells letter cases apart");
        var agent = agent(LINKED);
        holdingAKey(agent);
        putInAnotherLetterCase();

        assertIsOk(DELETE("/api/agents/" + agent.id));

        assertEquals(List.of(""), List.copyOf(filesUnder(workspaces).keySet()));
    }

    @Test
    void aLinkWhoseNameIsInAnotherLetterCaseIsRenamedAndDeletedAlone() throws IOException {
        assumeTrue(ignoresLetterCase(), "this file system tells letter cases apart");
        var agent = linked(Target.ANOTHER_AGENTS_WORKSPACE);
        putInAnotherLetterCase();
        var expected = filesUnder(base);
        var link = expected.remove("workspace/JF1609-Linked");
        assertNotNull(link);

        assertIsOk(rename(agent, RENAMED));
        assertEquals(link, filesUnder(base).get("workspace/" + RENAMED));
        assertIsOk(DELETE("/api/agents/" + agent.id));

        assertEquals(expected, filesUnder(base));
    }

    /** A rename that rolls back leaves no trace, the letter case of the name on the disk included. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRenameThatRollsBackPutsBackTheLetterCaseOfTheName(boolean link) throws IOException {
        assumeTrue(ignoresLetterCase(), "this file system tells letter cases apart");
        var agent = link ? linked(Target.ANOTHER_AGENTS_WORKSPACE) : agent(LINKED);
        putInAnotherLetterCase();
        var before = filesUnder(base);

        assertRollsBack(() -> rename(Agent.findById(agent.id)));

        assertEquals(before, filesUnder(base));
    }

    // --- helpers ---

    /** Moved twice: a move to the same name in another letter case changes nothing on macOS. */
    private void putInAnotherLetterCase() throws IOException {
        Files.move(workspaces.resolve(LINKED), workspaces.resolve("moving"));
        Files.move(workspaces.resolve("moving"), workspaces.resolve("JF1609-Linked"));
    }

    private boolean ignoresLetterCase() {
        return Files.exists(base.resolve("WORKSPACE"));
    }

    private static Agent agent(String name) {
        return Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
    }

    private Agent linkedTo(String name, Path target) throws IOException {
        var agent = agent(name);
        link(name, target);
        return agent;
    }

    private static Response create(String name) {
        return POST("/api/agents", "application/json", """
                {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """.formatted(name));
    }

    private static Response rename(Agent agent, String name) {
        return PUT("/api/agents/" + agent.id, "application/json", "{\"name\": \"" + name + "\"}");
    }

    private static void rename(Agent agent) {
        AgentService.update(agent, RENAMED, agent.modelProvider, agent.modelId, true);
    }

    private static void assertRollsBack(Runnable work) {
        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            work.run();
            throw new IllegalStateException("rolled back");
        }));
        assertEquals("rolled back", thrown.getMessage());
    }

    /** What deleting {@code agent} logs of agents. */
    private static List<String> loggedDeleting(Agent agent) {
        return EventLogger.captureForTest(() -> Tx.run(() -> AgentService.delete(Agent.findById(agent.id)))).stream()
                .filter(event -> "agent".equals(event.category()))
                .map(event -> event.level() + " " + event.message()).toList();
    }

    private static Long conversation(Agent agent, Long parentId) {
        return Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(agent.id), "web", "peer");
            conversation.parentConversation = parentId == null ? null : Conversation.findById(parentId);
            conversation.save();
            return conversation.id;
        });
    }

    private static Long taskRun(Agent agent) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agent.id);
            task.name = "jf1609-task";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.COMPLETED;
            task.scheduledAt = AppClock.now();
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = AppClock.now();
            run.completedAt = run.startedAt;
            run.status = TaskRun.Status.COMPLETED;
            run.save();
            return run.id;
        });
    }

    /** An image a turn of {@code agentName} saved in {@code conversation} or in the task run {@code run}. */
    private static Path savedImage(String agentName, Long conversation, Long run) throws IOException {
        var file = ToolContext.withScope(conversation, run, ToolImages::screenshotFile);
        ToolImages.write(agentName, file, ToolImagesTest.png(4, 3));
        var saved = AgentService.workspacePath(agentName).resolve(file);
        assertTrue(Files.exists(saved), "the image was saved");
        return saved;
    }

    private Path holdingAKey(Agent agent) throws IOException {
        var workspace = workspaces.resolve(agent.name);
        Files.writeString(workspace.resolve("key.txt"), "kept");
        return workspace;
    }

    /** Puts a link to {@code target} at {@code name} in the workspaces folder, in place of what is there. */
    private Path link(String name, Path target) throws IOException {
        deleteTree(workspaces.resolve(name));
        return Files.createSymbolicLink(workspaces.resolve(name), target);
    }

    /** Everything under {@code folder} by its path there, no link followed: a file's text, and where a link leads. */
    private static SortedMap<String, String> filesUnder(Path folder) throws IOException {
        var found = new TreeMap<String, String>();
        try (var files = Files.walk(folder)) {
            for (var file : files.toList()) {
                var what = Files.isSymbolicLink(file) ? "-> " + Files.readSymbolicLink(file)
                        : Files.isDirectory(file) ? "a folder" : Files.readString(file, StandardCharsets.ISO_8859_1);
                found.put(folder.relativize(file).toString(), what);
            }
        }
        return found;
    }

    private static void deleteTree(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(folder)) {
            for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }
}
