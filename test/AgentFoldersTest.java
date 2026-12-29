import agents.ConversationSink;
import agents.ParallelToolExecutor;
import agents.SystemPromptAssembler;
import agents.ToolContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.WorkspaceFiles;
import tools.AgentFolders;
import tools.FileSystemTools;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import utils.OwnFolders;
import utils.SandboxHiddenRoots;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1684: the operator gives a custom agent folders outside its workspace, each to read or to change. Its commands and
 * its file tool both follow the list, on the operator's own turn only, and some folders are never opened. The commands
 * really run, in this host's own sandbox.
 */
class AgentFoldersTest extends TransactionalUnitTest {

    private static final String AGENT = "jf1684-agent";

    private final ShellExecTool exec = new ShellExecTool();
    private final FileSystemTools files = new FileSystemTools();
    private Agent agent;
    /** In the home folder, which a custom agent's commands cannot read on macOS and find empty on Linux. */
    private Path base;
    private Path site;

    @BeforeEach
    void setUp() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        agent = AgentService.create(AGENT, "openrouter", "gpt-4.1");
        ConfigService.set("shell.allowlist", "echo,cat,ls,pwd");
        base = SandboxHiddenRoots.canonical(Path.of(System.getProperty("user.home")))
                .resolve("jclaw-jf1684-" + UUID.randomUUID());
        site = Files.createDirectories(base.resolve("site"));
        Files.writeString(site.resolve("notes.md"), "one\n");
        // The turns below run on the operator's or a guest's chat, whose row another thread may read.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    @AfterEach
    void tearDown() throws IOException {
        ConfigService.delete(key(AGENT));
        ConfigService.delete("shell.sandbox.homeReads");
        ShellSandboxDefaults.reset();
        deleteTree(HarnessSandbox.customAgentTempDir(AgentService.workspacePath(AGENT).toFile()));
        deleteTree(AgentService.workspacePath(AGENT));
        deleteTree(base);
    }

    // --- What the list opens ---

    @Test
    void aFolderToChangeIsEditedByACommandAndByTheFileTool() throws IOException {
        assumeWorkingSandbox();
        list(entry(site, "change"));
        var notes = site.resolve("notes.md");

        assertEquals("one\nshell", stdout(run(agent, "echo shell >> '%s'; cat '%s'".formatted(notes, notes))));
        assertEquals("File written successfully", files(agent, "writeFile", notes, "tool\n").substring(0, 25));
        assertEquals("tool\n", Files.readString(notes));
        assertEquals("tool\n", files(agent, "readFile", notes, null));
    }

    @Test
    void aFolderToReadIsReadAndNeverChanged() throws IOException {
        assumeWorkingSandbox();
        list(entry(site, "read"));
        var notes = site.resolve("notes.md");

        assertEquals("one", stdout(run(agent, "cat '%s'".formatted(notes))));
        assertEquals("one\n", files(agent, "readFile", notes, null));
        assertNotEquals(0, run(agent, "echo no >> '%s'".formatted(notes)).get("exitCode").getAsInt());
        assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.fsFolderReadOnly(notes.toString())),
                files(agent, "writeFile", notes, "no"));
        assertEquals("one\n", Files.readString(notes));
    }

    @Test
    void aFolderThatIsNotListedStaysClosed() throws IOException {
        assumeWorkingSandbox();
        var notes = site.resolve("notes.md");

        assertNotEquals(0, run(agent, "echo no >> '%s'".formatted(notes)).get("exitCode").getAsInt());
        assertTrue(files(agent, "readFile", notes, null).startsWith("Error: "));
        assertTrue(files(agent, "writeFile", notes, "no").startsWith("Error: "));
        assertEquals("one\n", Files.readString(notes));
    }

    @Test
    void aFolderToChangeInsideOneToReadIsChangedAndTheRestIsNot() throws IOException {
        assumeWorkingSandbox();
        list(entry(site, "change"), entry(base, "read"));
        var beside = Files.writeString(base.resolve("beside.md"), "beside\n");

        assertEquals("beside", stdout(run(agent, "cat '%s'; echo two >> '%s'".formatted(beside, site.resolve("notes.md")))));
        assertEquals("one\ntwo\n", Files.readString(site.resolve("notes.md")));
        assertNotEquals(0, run(agent, "echo no >> '%s'".formatted(beside)).get("exitCode").getAsInt());
        assertTrue(files(agent, "writeFile", beside, "no").startsWith("Error: "));
        assertTrue(files(agent, "writeFile", site.resolve("notes.md"), "three\n").startsWith("File written"));
        assertEquals("beside\n", Files.readString(beside));
        assertEquals("three\n", Files.readString(site.resolve("notes.md")));
    }

    @Test
    void aCommandStartsInAListedFolderAndInNoOther() {
        assumeWorkingSandbox();
        list(entry(site, "read"));

        assertEquals(site.toString(), stdout(json(onTurn(true, () -> exec.execute(command("pwd", site), agent)))));
        var refused = onTurn(true, () -> exec.execute(command("pwd", base), agent));
        assertTrue(refused.contains("Working directory must be within the agent workspace or a folder the operator opened"),
                refused);
    }

    @Test
    void aSubagentHasTheFoldersOfTheAgentItWasCopiedFrom() {
        assumeWorkingSandbox();
        list(entry(site, "change"));
        var copy = new Agent();
        copy.name = "jf1684-copy";
        copy.parentAgent = agent;
        copy.id = agent.id;

        assertEquals(0, run(copy, "echo copy >> '%s'".formatted(site.resolve("notes.md"))).get("exitCode").getAsInt());
        assertEquals("one\ncopy\n", files(copy, "readFile", site.resolve("notes.md"), null));
    }

    /** JF-136: what a file there says may come from anyone, so an edit of the agent's own files after it waits. */
    @Test
    void aFileReadInAListedFolderCountsAsOutsideText() {
        list(entry(site, "read"));
        var chat = ConversationService.create(agent, "web", "operator");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var messages = new ArrayList<ChatMessage>();

        ParallelToolExecutor.executeToolsParallel(List.of(new ToolCall("c1", "function",
                        new FunctionCall("filesystem", file("readFile", site.resolve("notes.md"), null)))),
                agent, chat.id, messages, null, null, null, new AtomicBoolean(false), new ConversationSink(chat), null);

        assertEquals("one\n", messages.getLast().content());
        assertTrue(ConversationService.hasReadOutsideContent(chat.id));
    }

    /** {@code shell.sandbox.homeReads} opens a folder to every custom agent for reading only. */
    @Test
    void aFolderToChangeInsideOneOpenToEveryAgentIsChanged() {
        assumeWorkingSandbox();
        ConfigService.set("shell.sandbox.homeReads", base.toString());
        list(entry(site, "change"));

        assertEquals("one\ntwo", stdout(run(agent, "echo two >> '%1$s'; cat '%1$s'".formatted(site.resolve("notes.md")))));
        assertNotEquals(0, run(agent, "echo no > '%s'".formatted(base.resolve("no.md"))).get("exitCode").getAsInt());
    }

    // --- When it does not count ---

    @Test
    void someoneElsesMessageKeepsTheAgentInItsWorkspace() throws IOException {
        assumeWorkingSandbox();
        list(entry(site, "change"));
        var notes = site.resolve("notes.md");

        assertTrue(onTurn(false, () -> files.execute(file("readFile", notes, null), agent)).startsWith("Error: "));
        assertTrue(onTurn(false, () -> files.execute(file("writeFile", notes, "guest"), agent)).startsWith("Error: "));
        onTurn(false, () -> exec.execute(command("echo guest >> '%s'".formatted(notes), null), agent));
        assertEquals("one\n", Files.readString(notes));
    }

    @Test
    void theListedFolderSwappedForALinkIsClosed() throws IOException {
        assumeWorkingSandbox();
        list(entry(site, "change"));
        var elsewhere = Files.createDirectories(base.resolve("elsewhere"));
        Files.move(site, base.resolve("moved"));
        Files.createSymbolicLink(site, elsewhere);

        run(agent, "echo no >> '%s'".formatted(site.resolve("new.md")));
        assertTrue(files(agent, "writeFile", site.resolve("new.md"), "no").startsWith("Error: "));
        assertFalse(Files.exists(elsewhere.resolve("new.md")));
    }

    /** The agent could otherwise put a link where the folder was, and be given the folder the link leads to. */
    @Test
    void aCommandCannotReplaceTheListedFolderItself() {
        assumeWorkingSandbox();
        list(entry(site, "change"));

        ConfigService.set("shell.allowlist", "rm,ln,mv");
        run(agent, "rm -rf '%s'; ln -s /etc '%s'; mv '%s' '%s'".formatted(site, site, site, base.resolve("away")));
        assertTrue(Files.isDirectory(site, LinkOption.NOFOLLOW_LINKS), "the folder is still a folder of its own");
    }

    @Test
    void aLinkInAListedFolderLeadsTheFileToolNowhereElse() throws IOException {
        list(entry(site, "change"));
        var secret = Files.writeString(base.resolve("secret.txt"), "secret");
        Files.createSymbolicLink(site.resolve("link.txt"), secret);

        var refused = ToolErrorTemplates.render(ToolErrorTemplates.fsFolderLink(site.resolve("link.txt").toString()));
        assertEquals(refused, files(agent, "readFile", site.resolve("link.txt"), null));
        assertEquals(refused, files(agent, "writeFile", site.resolve("link.txt"), "no"));
        assertEquals("secret", Files.readString(secret));
    }

    /** Its other name can lie in a folder the operator did not open. */
    @Test
    void theFileToolOpensNoFileWithASecondNameAndSaysWhy() throws IOException {
        list(entry(site, "change"));
        var secret = Files.writeString(base.resolve("secret.txt"), "secret");
        var second = Files.createLink(site.resolve("second.txt"), secret);

        var refused = ToolErrorTemplates.render(ToolErrorTemplates.fsFolderLink(second.toString()));
        assertEquals(refused, files(agent, "readFile", second, null));
        assertEquals(refused, files(agent, "writeFile", second, "no"));
        assertEquals("secret", Files.readString(secret));
    }

    // --- How a path is spelled ---

    @Test
    void whereTheDiskIgnoresLetterCaseSoDoTheFolders() throws IOException {
        assumeWorkingSandbox();
        var shouted = base.resolve("SITE");
        assumeTrue(Files.exists(shouted), "this disk tells letter cases apart");
        list(entry(site, "change"));

        assertEquals("one\n", files(agent, "readFile", shouted.resolve("NOTES.md"), null));
        assertEquals("File written successfully", files(agent, "writeFile", shouted.resolve("new.md"), "new").substring(0, 25));
        assertEquals("new", Files.readString(site.resolve("new.md")));
        assertEquals(site.toString(), stdout(json(onTurn(true, () -> exec.execute(command("pwd", shouted), agent)))));

        list(entry(site, "read"));
        assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.fsFolderReadOnly(shouted.resolve("new.md").toString())),
                files(agent, "writeFile", shouted.resolve("new.md"), "no"));
    }

    @Test
    void whereTheDiskTellsLetterCasesApartAFolderInAnotherCaseStaysClosed() throws IOException {
        var shouted = base.resolve("SITE");
        assumeTrue(!Files.exists(shouted), "this disk ignores letter case");
        Files.writeString(Files.createDirectory(shouted).resolve("notes.md"), "other");
        list(entry(site, "change"));

        assertTrue(files(agent, "readFile", shouted.resolve("notes.md"), null).startsWith("Error: "));
        assertTrue(files(agent, "writeFile", shouted.resolve("notes.md"), "no").startsWith("Error: "));
        assertEquals("other", Files.readString(shouted.resolve("notes.md")));
    }

    // --- What the prompt says ---

    @Test
    void thePromptNamesTheFoldersAndWhatTheAgentMayDoThere() {
        assertFalse(prompt().contains("Folders Outside Your Workspace"), "nothing is said while the list is empty");
        list(entry(site, "change"), entry(base, "read"));

        assertTrue(prompt().contains("""

                ## Folders Outside Your Workspace
                Your operator also lets you work in these folders, with `exec` and `filesystem`. Give their paths in full:
                - %s (read only)
                - %s (read and change)
                """.formatted(base, site)), prompt());
    }

    @Test
    void someoneElseTalkingToTheAgentIsNotToldOfItsFolders() {
        list(entry(site, "change"));

        assertTrue(onTurn(true, this::promptInThisChat).contains(site.toString()));
        assertFalse(onTurn(false, this::promptInThisChat).contains(site.toString()));
    }

    // --- What is refused ---

    @Test
    void jclawsOwnFoldersAndWhatHoldsThemAreRefused() throws IOException {
        var data = Files.createDirectories(SandboxHiddenRoots.current().getFirst());
        assertRefused("is", data, data);
        assertRefused("lies in", Files.createDirectories(data.resolve("jf1684")), data);
        Files.delete(data.resolve("jf1684"));
        assertRefused("holds", data.getParent(), null);
        var program = OwnFolders.program().getFirst();
        assertRefused("lies in", SandboxHiddenRoots.canonical(Play.applicationPath.toPath().resolve("docs")), program);
    }

    @Test
    void anotherAgentsWorkspaceAndTheFolderOfAllWorkspacesAreRefused() throws IOException {
        var other = Files.createDirectories(SandboxHiddenRoots.canonical(WorkspaceFiles.workspaceRoot())
                .resolve("jf1684-other-" + UUID.randomUUID()));
        try {
            assertRefused("lies in", other, other.getParent());
            assertRefused("holds", other.getParent(), null);
        } finally {
            Files.delete(other);
        }
    }

    @Test
    void secretFoldersAndWhatHoldsThemAreRefused() throws IOException {
        var home = Files.createDirectories(base.resolve("home"));
        var ssh = Files.createDirectories(home.resolve(".ssh/keys"));
        var gcloud = Files.createDirectories(home.resolve(".config/gcloud"));

        assertSecretRefused("lies in", ssh, home, ssh.getParent());
        assertSecretRefused("is", ssh.getParent(), home, ssh.getParent());
        assertSecretRefused("holds", gcloud.getParent(), home, gcloud);
        assertSecretRefused("holds", home, home, ssh.getParent());
        var projects = Files.createDirectories(home.resolve("Projects"));
        assertNull(AgentFolders.rejection(listOf(entry(projects, "change")), home.toString()));
        assertNull(AgentFolders.rejection(listOf("{\"path\":\"~/Projects\",\"access\":\"read\"}"), home.toString()));
    }

    /** The secret counts though it is not there yet: a folder that will hold it would be open to the agent by then. */
    @Test
    void theHomeFolderIsRefusedThoughItHoldsNoSecretYet() throws IOException {
        var home = Files.createDirectories(base.resolve("empty-home"));
        assertSecretRefused("holds", home, home, home.resolve(".ssh"));
    }

    @Test
    void aLinkIsRefusedWithTheFolderItLeadsTo() throws IOException {
        var link = Files.createSymbolicLink(base.resolve("link"), site);
        assertEquals("'%s' leads through a link to %s. Add that folder instead.".formatted(link, site),
                refusal(entry(link, "read")));
        assertEquals("There is no folder at '%s'.".formatted(base.resolve("missing")),
                refusal(entry(base.resolve("missing"), "read")));
        assertEquals("There is no folder at '%s'.".formatted(site.resolve("notes.md")),
                refusal(entry(site.resolve("notes.md"), "read")));
    }

    @Test
    void aFolderInsideOneTheAgentMayChangeIsRefused() throws IOException {
        var inner = Files.createDirectories(site.resolve("inner"));
        assertEquals("'%s' is inside '%s', which the agent may already change. Remove one of the two.".formatted(inner, site),
                refusal(entry(site, "change"), entry(inner, "read")));
        assertEquals("'%s' is on the list twice.".formatted(site), refusal(entry(site, "read"), entry(site, "change")));
        assertNull(refusal(entry(site, "read"), entry(inner, "change")));
    }

    @Test
    void aValueThatIsNoSuchListIsRefused() {
        var malformed = "The folders are a JSON list of {\"path\": \"…\", \"access\": \"read\" or \"change\"}.";
        for (var value : List.of("~/Projects", "{}", "[1]", "[{}]", "[{\"path\":\"/tmp\"}]",
                "[{\"path\":\"/tmp\",\"access\":\"write\"}]", "[{\"path\":1,\"access\":\"read\"}]")) {
            assertEquals(malformed, AgentFolders.rejection(value, "/home/op"), value);
        }
        assertEquals("'Projects' is not an absolute folder: start it with / or ~/",
                AgentFolders.rejection(listOf("{\"path\":\"Projects\",\"access\":\"read\"}"), "/home/op"));
        assertNull(AgentFolders.rejection("[]", "/home/op"));
        assertNull(AgentFolders.rejection("", "/home/op"));
    }

    @Test
    void aSaveIsRefusedWithTheReasonAndOnlyACustomAgentHasAList() {
        var refused = ConfigService.setWithSideEffects(key(AGENT), listOf(entry(Path.of("/"), "read")));
        assertNotNull(refused);
        assertTrue(refused.startsWith("'/' holds "), refused);
        assertNull(ConfigService.setWithSideEffects(key(AGENT), listOf(entry(site, "read"))));

        var custom = "Only a custom agent has a list of folders. The Main Agent has the switch Allow global paths.";
        assertEquals(custom, ConfigService.setWithSideEffects(key("main"), "[]"));
        assertEquals(custom, ConfigService.setWithSideEffects(key("jf1684-nobody"), "[]"));
    }

    // --- Linux, pinned on any host ---

    /** An outer folder goes in before an inner one, and both before a folder pinned in them, which a later bind would cover. */
    @Test
    void linuxArgvBindsTheFoldersRightAfterTheWorkspace() {
        var workspace = AgentService.workspacePath(AGENT).toFile();
        var argv = MountCheckFixture.withoutCheck(HarnessSandbox.customAgentLinuxArgv(List.of("true"), workspace, List.of(),
                List.of(new AgentFolders.Folder(site, true), new AgentFolders.Folder(base, false)), "/home/op",
                new HarnessSandbox.LinuxLimits(List.of(), false, false, List.of(), HarnessSandbox.LinuxPids.OWN,
                        HarnessSandbox.ProgramLock.NONE)));
        var own = SandboxHiddenRoots.canonical(workspace.toPath()).toString();
        int at = argv.indexOf("--bind");
        assertEquals(List.of("--bind", own, own,
                "--ro-bind-try", base.toString(), base.toString(),
                "--bind-try", site.toString(), site.toString()), argv.subList(at, at + 9));
    }

    @Test
    void linuxArgvBindsAFolderToChangeOverTheOneOpenToEveryAgent() {
        var argv = HarnessSandbox.customAgentLinuxArgv(List.of("true"), AgentService.workspacePath(AGENT).toFile(),
                List.of(base.toString()), List.of(new AgentFolders.Folder(site, true)), "/home/op",
                new HarnessSandbox.LinuxLimits(List.of(), false, false, List.of(), HarnessSandbox.LinuxPids.OWN,
                        HarnessSandbox.ProgramLock.NONE));

        var everyAgents = Collections.lastIndexOfSubList(argv, List.of("--ro-bind-try", base.toString(), base.toString()));
        var changed = Collections.indexOfSubList(argv, List.of("--bind-try", site.toString(), site.toString()));
        assertTrue(everyAgents >= 0 && everyAgents < changed, argv.toString());
    }

    /** What an MCP server outside the fence starts is locked on Linux by a bind, which only a folder a run writes in needs. */
    @Test
    void linuxLocksAProgramInAFolderToChangeAndNoneInAFolderToRead() {
        var workspace = AgentService.workspacePath(AGENT).toFile();
        var lock = new HarnessSandbox.ProgramLock(List.of(new HarnessSandbox.LockedPath(site.resolve("server.py"),
                HarnessSandbox.LockedPath.Shape.PRESENT)), List.of(site.resolve("srv")), false);

        assertEquals(lock, HarnessSandbox.confinedLinuxLock(lock, workspace, List.of(new AgentFolders.Folder(site, true),
                new AgentFolders.Folder(base, false)), "/home/op"));
        assertEquals(HarnessSandbox.ProgramLock.NONE, HarnessSandbox.confinedLinuxLock(lock, workspace,
                List.of(new AgentFolders.Folder(site, false)), "/home/op"));
    }

    /** The folder open to every agent is read-only, the one to change inside it is not, so a program there stays locked. */
    @Test
    void linuxLocksAProgramInAFolderToChangeInsideOneOpenToEveryAgent() throws IOException {
        var program = Files.writeString(site.resolve("server.py"), "original").toString();
        var lock = new HarnessSandbox.ProgramLock(List.of(new HarnessSandbox.LockedPath(Path.of(program),
                HarnessSandbox.LockedPath.Shape.PRESENT)), List.of(), false);

        var argv = HarnessSandbox.customAgentLinuxArgv(List.of("true"), AgentService.workspacePath(AGENT).toFile(),
                List.of(base.toString()), List.of(new AgentFolders.Folder(site, true)), "/home/op",
                new HarnessSandbox.LinuxLimits(List.of(), false, false, List.of(), HarnessSandbox.LinuxPids.OWN, lock));

        var changed = Collections.indexOfSubList(argv, List.of("--bind-try", site.toString(), site.toString()));
        var locked = Collections.lastIndexOfSubList(argv, List.of("--ro-bind", program, program));
        assertTrue(changed >= 0 && changed < locked, argv.toString());
    }

    // --- Helpers ---

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    private static String entry(Path folder, String access) {
        return "{\"path\":\"%s\",\"access\":\"%s\"}".formatted(folder, access);
    }

    private static String key(String agentName) {
        return "agent." + agentName + ".folders";
    }

    private static String listOf(String... entries) {
        return "[" + String.join(",", entries) + "]";
    }

    private static JsonObject json(String result) {
        return JsonParser.parseString(result).getAsJsonObject();
    }

    /** Saved as the page saves it, so a list a save refuses fails the test that made it. */
    private static void list(String... entries) {
        assertNull(ConfigService.setWithSideEffects(key(AGENT), listOf(entries)));
    }

    private static String refusal(String... entries) {
        return AgentFolders.rejection(listOf(entries), System.getProperty("user.home"));
    }

    private static void assertRefused(String how, Path folder, Path own) {
        var refusal = refusal(entry(folder, "read"));
        assertNotNull(refusal, folder.toString());
        assertTrue(refusal.startsWith("'%s' %s ".formatted(folder, how) + (own == null ? "" : own + ",")), refusal);
        assertTrue(refusal.endsWith(", which JClaw keeps for itself."), refusal);
    }

    private static void assertSecretRefused(String how, Path folder, Path home, Path secret) {
        assertEquals("'%s' %s %s, a place for secrets that no agent's command may read.".formatted(folder, how, secret),
                AgentFolders.rejection(listOf(entry(folder, "read")), home.toString()));
    }

    private JsonObject run(Agent who, String command) {
        return json(onTurn(true, () -> exec.execute(command(command, null), who)));
    }

    private static String stdout(JsonObject result) {
        assertEquals(0, result.get("exitCode").getAsInt(), result.toString());
        return result.get("output").getAsString();
    }

    private String files(Agent who, String action, Path path, String content) {
        return onTurn(true, () -> files.execute(file(action, path, content), who));
    }

    private static String command(String command, Path workdir) {
        var args = new JsonObject();
        args.addProperty("command", command);
        if (workdir != null) args.addProperty("workdir", workdir.toString());
        return args.toString();
    }

    private static String file(String action, Path path, String content) {
        var args = new JsonObject();
        args.addProperty("action", action);
        args.addProperty("path", path.toString());
        if (content != null) args.addProperty("content", content);
        return args.toString();
    }

    private String prompt() {
        return SystemPromptAssembler.assemble(agent, null, null).systemPrompt();
    }

    private String promptInThisChat() {
        var chat = ConversationService.findById(Objects.requireNonNull(ToolContext.conversationId()));
        return SystemPromptAssembler.assemble(agent, null, null, chat.channelType, null, chat).systemPrompt();
    }

    /** {@code body} on a turn of the operator's web chat, or of a stranger's Telegram chat. */
    private <T> T onTurn(boolean operator, Supplier<T> body) {
        var chat = ConversationService.create(agent, operator ? "web" : "telegram", operator ? "operator" : "6262").id;
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return OwnerTagFixture.inChat(operator, chat, () -> ToolContext.withConversation(chat, body));
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var all = Files.walk(root)) {
            for (var p : all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
