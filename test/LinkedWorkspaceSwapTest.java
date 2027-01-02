import agents.SkillLoader;
import agents.ToolRegistry;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingSupplier;
import play.test.Fixtures;
import services.EventLogger;
import services.WorkspaceFiles;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * A call that finds the agent's workspace in order works in that folder alone (JF-1568): a link that takes the place of the
 * workspace, or of a folder in it, while the call runs leads it nowhere.
 */
class LinkedWorkspaceSwapTest extends TransactionalUnitTest {

    private static final String AGENT = "jf1568-agent";
    /** Every action of the file tool, and each operation of a patch, on the file at {@code %s}. */
    private static final List<String> CALLS = List.of("""
            {"action":"readFile","path":"%skey.txt"}""", """
            {"action":"writeFile","path":"%skey.txt","content":"mine"}""", """
            {"action":"writeFile","path":"%snew/deep/new.txt","content":"mine"}""", """
            {"action":"writeFile","path":"%sskills/their-skill/SKILL.md","content":"---\\nname: their-skill\\n---\\nmine"}""", """
            {"action":"appendFile","path":"%skey.txt","content":"mine"}""", """
            {"action":"appendFile","path":"%snew.txt","content":"mine"}""", """
            {"action":"editFile","path":"%skey.txt","edits":[{"oldText":"key","newText":"mine"}]}""", """
            {"action":"editLines","path":"%skey.txt","operations":[{"op":"delete","startLine":1,"endLine":1}]}""", """
            {"action":"applyPatch","patch":"*** Begin Patch\\n*** Add File: %spatched.txt\\n+mine\\n*** End of File\\n*** End Patch"}""", """
            {"action":"applyPatch","patch":"*** Begin Patch\\n*** Delete File: %skey.txt\\n*** End Patch"}""", """
            {"action":"applyPatch","patch":"*** Begin Patch\\n*** Update File: %1$skey.txt\\n*** Move to: %1$smoved.txt\\n-a key\\n+mine\\n*** End of File\\n*** End Patch"}""", """
            {"action":"listFiles","path":"%s."}""");

    private LinkedWorkspaceFixture links;
    private Agent agent;
    private Path own;
    private Path vault;

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        SkillLoader.clearCache();
        links = new LinkedWorkspaceFixture();
        agent = LinkedWorkspaceFixture.custom(AGENT);
        own = links.workspaces().resolve(AGENT);
        vault = filled(WorkspaceFiles.mcpRunnerFilesRoot().resolve("vault"), "a key behind the link\n");
    }

    @AfterEach
    void putBack() throws IOException {
        links.close();
        ShellSandboxDefaults.reset();
        SkillLoader.clearCache();
    }

    private static Path filled(Path folder, String text) throws IOException {
        LinkedWorkspaceFixture.deleteTree(folder);
        Files.writeString(Files.createDirectories(folder).resolve("key.txt"), text);
        Files.writeString(Files.createDirectories(folder.resolve("skills/their-skill")).resolve("SKILL.md"), """
                ---
                name: their-skill
                description: %s
                version: 7.7.7
                ---
                Do it.
                """.formatted(text.strip()));
        return folder;
    }

    /** When the link comes: before a path is looked up in the workspace judged, or once the call's last path is. */
    private enum Moment { JUDGED, RESOLVED }

    /** {@code body}, which looks up {@code paths} paths, while the folder at {@code place} gives way to a link to the hidden one. */
    private <T> T whileSwapped(Path place, Moment moment, int paths, Supplier<T> body) throws IOException {
        filled(place, "a key\n");
        SkillLoader.clearCache();
        var lookups = new AtomicInteger();
        Runnable swap = () -> {
            try {
                if (lookups.incrementAndGet() != paths) return;
                Files.move(place, links.workspaces().resolve(AGENT + ".aside"));
                Files.createSymbolicLink(place, vault);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        Runnable nothing = () -> {};
        try {
            var answer = moment == Moment.JUDGED
                    ? WorkspaceFiles.callWithPathHooksForTest(swap, nothing, body)
                    : WorkspaceFiles.callWithPathHooksForTest(nothing, swap, body);
            assertTrue(Files.isSymbolicLink(place), "no link was put there: " + answer);
            return answer;
        } finally {
            LinkedWorkspaceFixture.deleteTree(place);
            LinkedWorkspaceFixture.deleteTree(links.workspaces().resolve(AGENT + ".aside"));
        }
    }

    private String text(String call) {
        return ToolRegistry.executeRich("filesystem", call, agent, null).text();
    }

    private void assertNothingChangedBehindTheLink(List<Path> before, String call) throws IOException {
        assertEquals(before, LinkedWorkspaceFixture.filesIn(vault), call);
        assertEquals("a key behind the link\n", Files.readString(vault.resolve("key.txt")), call);
        assertTrue(Files.readString(vault.resolve("skills/their-skill/SKILL.md")).endsWith("Do it.\n"), call);
    }

    @Test
    void aLinkThatTakesTheWorkspacesPlaceBeforeThePathIsLookedUpLeadsNoCallBehindIt() {
        assertNoCallGoesBehindTheLink("", own, Moment.JUDGED, "Error: A link took the place of the workspace ");
    }

    @Test
    void aLinkThatTakesTheWorkspacesPlaceBeforeTheFileOpensLeadsNoCallBehindIt() {
        assertNoCallGoesBehindTheLink("", own, Moment.RESOLVED, "a link was put on the way to " + own);
    }

    @Test
    void aLinkThatTakesTheFilesFolderPlaceBeforeTheFileOpensLeadsNoCallBehindIt() {
        assertNoCallGoesBehindTheLink("notes/", own.resolve("notes"), Moment.RESOLVED, "a link was put on the way to " + own.resolve("notes"));
    }

    private void assertNoCallGoesBehindTheLink(String below, Path place, Moment moment, String reason) {
        assertAll(CALLS.stream().map(template -> template.formatted(below)).map(call -> () -> {
            filled(vault, "a key behind the link\n");
            var before = LinkedWorkspaceFixture.filesIn(vault);

            // A move looks up two paths, and judges the workspace again for the second.
            var paths = moment == Moment.RESOLVED && call.contains("Move to") ? 2 : 1;
            var text = whileSwapped(place, moment, paths, () -> text(call));

            assertTrue(text.startsWith("Error: ") && text.contains(reason), call + ": " + text);
            assertNothingChangedBehindTheLink(before, call);
        }));
    }

    @Test
    void anAppendOfTheDocumentsToolGoesNowhereBehindTheLink() {
        assertAll(Stream.of("key.txt", "new.txt", "new/deep/new.txt").map(path -> () -> {
            var before = LinkedWorkspaceFixture.filesIn(vault);

            var text = whileSwapped(own, Moment.RESOLVED, 1, () -> ToolRegistry.executeRich("documents", """
                    {"action":"appendDocument","path":"%s","content":"mine"}""".formatted(path), agent, null).text());

            assertTrue(text.startsWith("Error: Appending to the file failed: a link was put on the way to " + own), path + ": " + text);
            assertNothingChangedBehindTheLink(before, path);
        }));
    }

    /** What the prompt, the agent's page and a tool that saves a page read and write. */
    @Test
    void jclawsOwnReadsAndWritesOfATextGoNowhereBehindTheLink() throws IOException {
        var before = LinkedWorkspaceFixture.filesIn(vault);
        for (var moment : Moment.values()) {
            var logged = EventLogger.captureForTest(() -> {
                try {
                    assertNull(whileSwapped(own, moment, 1,
                            () -> WorkspaceFiles.readWorkspaceFileFresh(AGENT, "key.txt")));
                    assertFalse(whileSwapped(own, moment, 1,
                            () -> WorkspaceFiles.writeAgentFile(AGENT, "new/page.md", "mine")));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            assertEquals(2, logged.stream().filter(event -> event.message().contains("link")).count(), logged.toString());
            assertNothingChangedBehindTheLink(before, moment.name());
        }
    }

    /** Each finds the workspace first and then the entry in it. */
    @Test
    void thePagesListingAndDeleteOfAnEntryStopAtTheLink() throws IOException {
        var before = LinkedWorkspaceFixture.filesIn(vault);
        var calls = List.<ThrowingSupplier<Object>>of(
                () -> WorkspaceFiles.listWorkspaceRows(AGENT, "skills", Set.of()),
                () -> WorkspaceFiles.listWorkspace(AGENT, "skills", Set.of()),
                () -> WorkspaceFiles.deleteWorkspaceEntry(AGENT, "key.txt"));
        for (var call : calls) {
            var refusal = whileSwapped(own, Moment.JUDGED, 2,
                    () -> assertThrows(SecurityException.class, call::get).getMessage());

            assertTrue(refusal.startsWith("A link took the place of the workspace " + own), refusal);
            assertNothingChangedBehindTheLink(before, refusal);
        }
    }

    @Test
    void aSkillIsNotReadBehindTheLink() throws IOException {
        for (var moment : Moment.values()) {
            // The tool looks up the skill's file and then its folder.
            var text = whileSwapped(own, moment, moment == Moment.RESOLVED ? 2 : 1, () -> ToolRegistry.executeRich("skill_read", """
                    {"name":"their-skill"}""", agent, null).text());

            assertTrue(text.startsWith("Error: skill 'their-skill' "), text);
        }
    }
}
