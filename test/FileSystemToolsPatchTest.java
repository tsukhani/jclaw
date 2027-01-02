import models.Agent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.AgentService;
import tools.FileSystemTools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/**
 * applyPatch coverage for {@link FileSystemTools}: parser error reporting
 * (line-numbered malformed-patch messages), sandbox enforcement of paths
 * encoded inside the patch body (Add File / Move to escapes, skill-creator
 * guard), plan-phase validation (Add-exists, Delete-missing, chunk shape,
 * anchors, uniqueness), and mid-apply rollback.
 */
class FileSystemToolsPatchTest extends TransactionalUnitTest {

    private static final String AGENT_NAME = "fstools-patch-agent";
    private static final String NO_MATCH = "op #1 Update File 'lines.txt' chunk #1 context did not match the current file "
            + "content. Regenerate the chunk against the latest file state.";

    private FileSystemTools tool;
    private Agent agent;
    private Path workspace;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        tool = new FileSystemTools();
        agent = AgentService.create(AGENT_NAME, "openrouter", "gpt-4.1");
        workspace = AgentService.workspacePath(AGENT_NAME);
    }

    @AfterAll
    static void cleanup() {
        deleteDir(AgentService.workspacePath(AGENT_NAME));
    }

    private String applyPatch(String patch) {
        return tool.execute("{\"action\": \"applyPatch\", \"patch\": " + jsonEscape(patch) + "}", agent);
    }

    // ==================== Top-level validation ====================

    @Test
    void applyPatchWithoutPatchFieldIsRejected() {
        var result = tool.execute("""
                {"action": "applyPatch"}
                """, agent);
        assertTrue(result.startsWith("Error: applyPatch requires a non-empty 'patch' field"), "got: " + result);
    }

    @Test
    void applyPatchWhitespaceOnlyPatchIsRejected() {
        var result = tool.execute("""
                {"action": "applyPatch", "patch": "   \\n  "}
                """, agent);
        assertTrue(result.startsWith("Error: applyPatch requires a non-empty 'patch' field"), "got: " + result);
    }

    @Test
    void applyPatchWithNoFileOperationsIsRejected() {
        var result = applyPatch("""
                *** Begin Patch
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: patch contains no file operations"), "got: " + result);
    }

    // ==================== Parser errors (line-numbered) ====================

    @Test
    void applyPatchMissingBeginHeaderIsMalformed() {
        var result = applyPatch("""
                *** Update File: x.txt
                -old
                +new
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: malformed patch at line 1"), "got: " + result);
        assertTrue(result.contains("missing '*** Begin Patch' header"), "got: " + result);
    }

    @Test
    void applyPatchUnexpectedDirectiveIsMalformed() {
        var result = applyPatch("""
                *** Begin Patch
                *** Rename File: a.txt
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: malformed patch"), "got: " + result);
        assertTrue(result.contains("Unexpected directive"), "got: " + result);
        assertTrue(result.contains("Rename File"), "got: " + result);
    }

    @Test
    void applyPatchMissingEndPatchFooterIsMalformed() throws Exception {
        Files.writeString(workspace.resolve("ghost.txt"), "boo\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Delete File: ghost.txt
                """);
        assertTrue(result.startsWith("Error: malformed patch"), "got: " + result);
        assertTrue(result.contains("missing '*** End Patch' footer"), "got: " + result);
        assertTrue(Files.exists(workspace.resolve("ghost.txt")),
                "parse failure must not delete anything");
    }

    @Test
    void applyPatchAddFileBodyLineWithoutPlusIsMalformed() {
        var result = applyPatch("""
                *** Begin Patch
                *** Add File: bad.txt
                no-plus-line
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: malformed patch at line 3"), "got: " + result);
        assertTrue(result.contains("must start with '+'"), "got: " + result);
        assertFalse(Files.exists(workspace.resolve("bad.txt")));
    }

    @Test
    void applyPatchAddFileMissingEndOfFileTerminatorIsMalformed() {
        var result = applyPatch("*** Begin Patch\n*** Add File: never.txt\n+data");
        assertTrue(result.startsWith("Error: malformed patch"), "got: " + result);
        assertTrue(result.contains("Add File missing '*** End of File' terminator"), "got: " + result);
        assertFalse(Files.exists(workspace.resolve("never.txt")));
    }

    @Test
    void applyPatchUpdateFileWithNoChunksIsMalformed() throws Exception {
        Files.writeString(workspace.resolve("empty-chunks.txt"), "x\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: empty-chunks.txt
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: malformed patch"), "got: " + result);
        assertTrue(result.contains("has no chunks"), "got: " + result);
        assertEquals("x\n", Files.readString(workspace.resolve("empty-chunks.txt")));
    }

    @Test
    void applyPatchUpdateChunkLineWithBadPrefixIsMalformed() throws Exception {
        Files.writeString(workspace.resolve("badchunk.txt"), "x\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: badchunk.txt
                ?what
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: malformed patch at line 3"), "got: " + result);
        assertTrue(result.contains("must start with ' ', '+', '-', or '@@'"), "got: " + result);
    }

    @Test
    void applyPatchHalfOpenAnchorLineIsNotAnAnchor() throws Exception {
        // "@@ not closed" starts with @@ but doesn't end with @@ — it is NOT an
        // anchor line, and since it doesn't carry a valid chunk prefix either,
        // the parser rejects it rather than silently treating it as an anchor.
        Files.writeString(workspace.resolve("halfanchor.txt"), "x\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: halfanchor.txt
                @@ not closed
                -x
                +y
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: malformed patch at line 3"), "got: " + result);
        assertTrue(result.contains("must start with"), "got: " + result);
        assertEquals("x\n", Files.readString(workspace.resolve("halfanchor.txt")));
    }

    @Test
    void applyPatchToleratesLeadingBlankLinesAndBlankLinesInAddBody() throws Exception {
        // Leading blank lines before *** Begin Patch are skipped; a blank line
        // inside an Add File body becomes an empty line in the created file.
        var result = applyPatch("\n\n*** Begin Patch\n*** Add File: gap.txt\n+first\n\n+third\n*** End of File\n*** End Patch\n");
        assertTrue(result.contains("1 added"), "got: " + result);
        assertEquals("first\n\nthird", Files.readString(workspace.resolve("gap.txt")));
    }

    // ==================== Sandbox enforcement inside the patch body ====================

    @Test
    void applyPatchAddFileEscapingWorkspaceIsBlocked() {
        var result = applyPatch("""
                *** Begin Patch
                *** Add File: ../patch-escape.txt
                +evil
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error"), "got: " + result);
        assertTrue(result.contains("escapes the workspace"), "got: " + result);
        assertFalse(Files.exists(workspace.resolveSibling("patch-escape.txt")),
                "escaped path must never be created on disk");
    }

    @Test
    void applyPatchMoveToEscapingWorkspaceIsBlocked() throws Exception {
        Files.writeString(workspace.resolve("moveme.txt"), "content\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: moveme.txt
                *** Move to: ../stolen.txt
                -content
                +changed
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error"), "got: " + result);
        assertTrue(result.contains("escapes the workspace"), "got: " + result);
        assertEquals("content\n", Files.readString(workspace.resolve("moveme.txt")),
                "source file must be untouched when the move target escapes");
        assertFalse(Files.exists(workspace.resolveSibling("stolen.txt")));
    }

    @Test
    void applyPatchIntoSkillCreatorIsBlockedForNonMainAgent() {
        var result = applyPatch("""
                *** Begin Patch
                *** Add File: skills/skill-creator/hack.txt
                +payload
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error"), "got: " + result);
        assertTrue(result.contains("read-only"), "got: " + result);
        assertFalse(Files.exists(workspace.resolve("skills/skill-creator/hack.txt")));
    }

    // ==================== Plan-phase validation ====================

    @Test
    void applyPatchAddFileThatAlreadyExistsIsRejected() throws Exception {
        Files.writeString(workspace.resolve("dup-add.txt"), "keep me\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Add File: dup-add.txt
                +clobber
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: op #1 Add File"), "got: " + result);
        assertTrue(result.contains("file already exists"), "got: " + result);
        assertEquals("keep me\n", Files.readString(workspace.resolve("dup-add.txt")));
    }

    @Test
    void applyPatchDeleteMissingFileIsRejected() {
        var result = applyPatch("""
                *** Begin Patch
                *** Delete File: not-there.txt
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: op #1 Delete File"), "got: " + result);
        assertTrue(result.contains("file does not exist"), "got: " + result);
    }

    @Test
    void applyPatchChunkWithOnlyAddLinesIsRejected() throws Exception {
        // A chunk needs at least one context or removal line to anchor the
        // edit; pure additions are ambiguous and must be rejected untouched.
        Files.writeString(workspace.resolve("addonly.txt"), "base\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: addonly.txt
                +floating addition
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error"), "got: " + result);
        assertTrue(result.contains("no removal or context lines"), "got: " + result);
        assertEquals("base\n", Files.readString(workspace.resolve("addonly.txt")));
    }

    @Test
    void applyPatchAnchorNotFoundIsRejected() throws Exception {
        Files.writeString(workspace.resolve("anchored-miss.txt"), "alpha\nbeta\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: anchored-miss.txt
                @@ nonexistent anchor @@
                -alpha
                +ALPHA
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error"), "got: " + result);
        assertTrue(result.contains("anchor 'nonexistent anchor' not found"), "got: " + result);
        assertEquals("alpha\nbeta\n", Files.readString(workspace.resolve("anchored-miss.txt")));
    }

    @Test
    void applyPatchAnchorDisambiguatesDuplicateContext() throws Exception {
        // The same context appears twice; the @@ anchor restricts the search
        // to the region after the anchor, so only the second copy changes.
        Files.writeString(workspace.resolve("anchored.ini"),
                "[section one]\nvalue = 0\n[section two]\nvalue = 0\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: anchored.ini
                @@ [section two] @@
                -value = 0
                +value = 1
                *** End of File
                *** End Patch
                """);
        assertTrue(result.contains("1 updated"), "got: " + result);
        assertEquals("[section one]\nvalue = 0\n[section two]\nvalue = 1\n",
                Files.readString(workspace.resolve("anchored.ini")),
                "only the occurrence after the anchor may change");
    }

    @Test
    void applyPatchUnanchoredDuplicateContextIsRejected() throws Exception {
        Files.writeString(workspace.resolve("dup-ctx.ini"),
                "[section one]\nvalue = 0\n[section two]\nvalue = 0\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: dup-ctx.ini
                -value = 0
                +value = 9
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error"), "got: " + result);
        assertTrue(result.contains("context is not unique"), "got: " + result);
        assertTrue(result.contains("@@ anchor @@"),
                "error must suggest anchoring: " + result);
        assertEquals("[section one]\nvalue = 0\n[section two]\nvalue = 0\n",
                Files.readString(workspace.resolve("dup-ctx.ini")));
    }

    @Test
    void applyPatchEmptyAnchorBehavesAsUnanchored() throws Exception {
        // "@@ @@" carries no anchor text → treated as no anchor; a unique
        // context still applies cleanly.
        Files.writeString(workspace.resolve("empty-anchor.txt"), "solo line\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: empty-anchor.txt
                @@ @@
                -solo line
                +SOLO LINE
                *** End of File
                *** End Patch
                """);
        assertTrue(result.contains("1 updated"), "got: " + result);
        assertEquals("SOLO LINE\n", Files.readString(workspace.resolve("empty-anchor.txt")));
    }

    @Test
    void applyPatchContextLinesAnchorTheEdit() throws Exception {
        // Space-prefixed context lines participate in matching and are kept
        // verbatim in the output.
        Files.writeString(workspace.resolve("ctx.txt"), "keep\nold\nkeep2\n");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: ctx.txt
                 keep
                -old
                +new
                 keep2
                *** End of File
                *** End Patch
                """);
        assertTrue(result.contains("1 updated"), "got: " + result);
        assertEquals("keep\nnew\nkeep2\n", Files.readString(workspace.resolve("ctx.txt")));
    }

    // ==================== Line endings, and a last line without one ====================

    @Test
    void updatesTheLastLineOfAFileWithNoTrailingNewline() throws Exception {
        assertEquals("a\nc", updated("a\nb", " a\n-b\n+c\n"));
    }

    @Test
    void updatesACrlfFileAndKeepsItsLineEndings() throws Exception {
        assertEquals("a\r\nc\r\n", updated("a\r\nb\r\n", " a\n-b\n+c\n"));
        assertEquals("a\r\nc", updated("a\r\nb", " a\n-b\n+c\n"));
        assertEquals("a\r\nc\r\n", updated("a\r\nb\r\n", " a\r\n-b\r\n+c\r\n"), "a patch written with CRLF itself");
    }

    @Test
    void theLastLineOfAFileThatAddFileCreatedIsUpdatedByASecondPatch() throws Exception {
        var file = workspace.resolve("added-then-updated.txt");
        Files.deleteIfExists(file);

        assertEquals("Applied patch: 1 added, 0 updated, 0 deleted (files: added-then-updated.txt)", applyPatch("""
                *** Begin Patch
                *** Add File: added-then-updated.txt
                +a
                +b
                *** End of File
                *** End Patch
                """));
        assertEquals("a\nb", Files.readString(file));

        assertEquals("Applied patch: 0 added, 1 updated, 0 deleted (files: added-then-updated.txt)", applyPatch("""
                *** Begin Patch
                *** Update File: added-then-updated.txt
                 a
                -b
                +c
                *** End of File
                *** End Patch
                """));
        assertEquals("a\nc", Files.readString(file));
    }

    @Test
    void aFileWithNoTrailingNewlineStillHasNoneWhenItsLastLineChanges() throws Exception {
        assertEquals("a\nb\nc", updated("a\nb", " b\n+c\n"), "a line added after the last");
        assertEquals("a\r\nb\r\nc", updated("a\r\nb", " b\n+c\n"), "a line added after the last of a CRLF file");
        assertEquals("a", updated("a\nb", " a\n-b\n"), "the last line removed, with context");
        assertEquals("a", updated("a\nb", "-b\n"), "the last line removed, alone");
        assertEquals("", updated("a\nb", "-a\n-b\n"), "every line removed");
        assertEquals("c", updated("", "-\n+c\n"), "an empty file is one empty line, as for editLines");
        assertEquals("c\nb", updated("a\nb", "-a\n+c\n"), "another line than the last");
        assertEquals("a\nd", updated("a\nb", "-b\n+c\n@@ @@\n-c\n+d\n"), "the last line changed twice");
    }

    @Test
    void everyChunkAppliesToACrlfFile() throws Exception {
        assertEquals("one\r\n1\r\ntwo\r\n2\r\n2b\r\n", updated("one\r\nv\r\ntwo\r\nv\r\n\r\n",
                "@@ one @@\n-v\n+1\n@@ two @@\n-v\n-\n+2\n+2b\n"));
    }

    @Test
    void anAnchorLimitsAChunkToTheLinesFromItOnInACrlfFile() throws Exception {
        assertEquals("v\r\n[two]\r\n1\r\n", updated("v\r\n[two]\r\nv\r\n", "@@ [two] @@\n-v\n+1\n"));
        assertEquals("v\r\n[two]\r\n1\r\n", updated("v\r\n[two]\r\nv\r\n", "@@ [two] @@\n [two]\n-v\n+1\n"));
        assertEquals(NO_MATCH, refused("v\r\n[two]\r\n", "@@ [two] @@\n-v\n+1\n"));
        assertEquals(NO_MATCH, refused("  v\r\n", "@@ v @@\n-  v\n+1\n"), "the anchor starts inside the line, past the match");
    }

    @Test
    void aChunkIsRefusedInACrlfFileUnlessItMatchesWholeLinesInOnePlace() throws Exception {
        assertEquals(NO_MATCH, refused("a\r\nb\r\n", " a\n-c\n+d\n"));
        assertEquals(NO_MATCH, refused("ab\r\n", "-b\n+c\n"));
        assertEquals(NO_MATCH, refused("ab", "-b\n+c\n"));
        assertEquals(NO_MATCH, refused("a\r\nb\r\n", " b\n-\n"), "a final newline is no empty last line");
        assertEquals("op #1 Update File 'lines.txt' chunk #1 context is not unique. "
                        + "Add an @@ anchor @@ line or include more context.",
                refused("v\r\nx\r\nv\r\n", "-v\n+1\n"));
    }

    @Test
    void anUpdateKeepsTheEndingOfEachLineOfAFileThatMixesThem() throws Exception {
        assertEquals("a\nB\r\nc\n", updated("a\nb\r\nc\n", " a\n-b\n+B\n c\n"));
        assertEquals("A\r\nb\nc\r\n", updated("a\r\nb\nc\r\n", "-a\n+A\n"));
        assertEquals("a\nb\r\nnew\r\nc\nd", updated("a\nb\r\nc\nd", " b\n+new\n c\n"));
        assertEquals("a\r\nb\nx\nc\r\n", updated("a\r\nb\nc\r\n", " a\n b\n+x\n c\n"), "an added line ends as the one before it");
        assertEquals("a\rB\rc", updated("a\rb\rc", " a\n-b\n+B\n"));
    }

    @Test
    void theFirstLineOfACrlfFileIsUpdatedAfterItsByteOrderMarkWhichStays() throws Exception {
        assertEquals("\uFEFFx\r\nb\r\n", updated("\uFEFFa\r\nb\r\n", "-a\n+x\n"));
        assertEquals("\uFEFFx\r\nb\r\n", updated("\uFEFFa\r\nb\r\n", "@@ a @@\n-a\n+x\n"), "anchored at that line");
        assertEquals("\uFEFFx\r\na\r\n", updated("\uFEFFa\r\n", "+x\n a\n"), "a line added before it");
        assertEquals("\uFEFFb\r\n", updated("\uFEFFa\r\nb\r\n", "-a\n"), "that line removed");
        assertEquals("\uFEFFx", updated("\uFEFFa", "-a\n+x\n"), "no newline at all");
    }

    @Test
    void aByteOrderMarkCountsOnlyWhereTheChunkWritesItOrPastTheStartOfTheFile() throws Exception {
        assertEquals("x\r\nb\r\n", updated("\uFEFFa\r\nb\r\n", "-\uFEFFa\n+x\n"), "a chunk that removes the mark");
        assertEquals(NO_MATCH, refused("a\r\n\uFEFFb\r\n", "-b\n+c\n"));
        assertEquals("op #1 Update File 'lines.txt' chunk #1 context is not unique. "
                        + "Add an @@ anchor @@ line or include more context.",
                refused("\uFEFFv\r\nx\r\nv\r\n", "-v\n+1\n"));
    }

    /** The chunk's own text, line endings included, comes before whole lines, which would match elsewhere or not at all. */
    @Test
    void aChunkTheFileHoldsExactlyAsWrittenIsAppliedThere() throws Exception {
        assertEquals("a\r\nb\nd\n", updated("a\r\nb\nc\n", " b\n-c\n+d\n"));
        assertEquals("x\nb\r\nc\n", updated("a\nb\r\nc\n", "-a\n+x\n"));
        assertEquals("a\r\nb\nx\n", updated("a\r\nb\na\n", "-a\n+x\n"), "the line that ends as the chunk does");
        assertEquals("x\nb\na", updated("a\nb\na", "-a\n+x\n"), "the line that ends as the chunk does, not the last");
        assertEquals("  x\nb\n", updated("  a\nb\n", "-a\n+x\n"), "a first line given without its indentation");
        assertEquals("", updated("a\n", "-a\n"));
    }

    @Test
    void anUpdateThatMovesACrlfFileKeepsItsLineEndings() throws Exception {
        var from = Files.writeString(workspace.resolve("crlf-from.txt"), "a\r\nb\r\n");
        var to = workspace.resolve("crlf-to.txt");

        applyPatch("""
                *** Begin Patch
                *** Update File: crlf-from.txt
                *** Move to: crlf-to.txt
                -b
                +c
                *** End of File
                *** End Patch
                """);

        assertEquals("a\r\nc\r\n", Files.readString(to));
        assertFalse(Files.exists(from));
    }

    // ==================== Mid-apply failure & rollback ====================

    @Test
    void applyPatchRollsBackCommittedOpsWhenALaterOpFailsToWrite() throws Exception {
        // Op #1 (Update) succeeds; op #2 (Add) passes plan-phase validation
        // (target doesn't exist) but fails at write time because its parent
        // "directory" is a regular file. The already-applied update must be
        // rolled back to the pre-patch content.
        Files.writeString(workspace.resolve("rollback-a.txt"), "original\n");
        Files.writeString(workspace.resolve("rollback-blocker.txt"), "i am a file");
        var result = applyPatch("""
                *** Begin Patch
                *** Update File: rollback-a.txt
                -original
                +CHANGED
                *** End of File
                *** Add File: rollback-blocker.txt/child.txt
                +nested
                *** End of File
                *** End Patch
                """);
        assertTrue(result.startsWith("Error: applying Add File"), "got: " + result);
        assertEquals("original\n", Files.readString(workspace.resolve("rollback-a.txt")),
                "committed update must be rolled back after the later op fails");
        assertEquals("i am a file", Files.readString(workspace.resolve("rollback-blocker.txt")),
                "the blocking file must survive unchanged");
    }

    // ==================== Helpers ====================

    /** What a file holding {@code before} holds once an update of {@code chunks} has applied to it. */
    private String updated(String before, String chunks) throws IOException {
        var file = Files.writeString(workspace.resolve("lines.txt"), before);
        assertEquals("Applied patch: 0 added, 1 updated, 0 deleted (files: lines.txt)", applyPatch(updateOfLines(chunks)));
        return Files.readString(file);
    }

    /** What broke, for an update of {@code chunks} that is refused and leaves the file as it was. */
    private String refused(String before, String chunks) throws IOException {
        var file = Files.writeString(workspace.resolve("lines.txt"), before);
        var result = applyPatch(updateOfLines(chunks));
        assertEquals(before, Files.readString(file));
        return result.lines().findFirst().orElseThrow().replaceFirst("^Error: ", "");
    }

    private static String updateOfLines(String chunks) {
        return "*** Begin Patch\n*** Update File: lines.txt\n" + chunks + "*** End of File\n*** End Patch\n";
    }

    /** JSON-escape a string for embedding in a tool-call arg blob. */
    private static String jsonEscape(String raw) {
        var sb = new StringBuilder("\"");
        IntStream.range(0, raw.length()).forEach(i -> {
            var c = raw.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append("\\u%04x".formatted((int) c));
                    else sb.append(c);
                }
            }
        });
        sb.append('"');
        return sb.toString();
    }

    /**
     * A patch that fails part-way puts back what it changed by name. A link put at one of those names meanwhile, as a
     * fenced command can while the patch runs, is not written through, nor a file another name shares; a plain file is
     * put back as it was, and a deleted one made again.
     */
    @Test
    void aRollbackPutsBackEachFileWithoutWritingThroughALinkAtItsName() throws Exception {
        var elsewhere = Files.createDirectories(workspace.resolve("elsewhere"));
        var linkedTo = Files.writeString(elsewhere.resolve("server.js"), "ORIGINAL");
        var sharedWith = Files.writeString(elsewhere.resolve("shared.js"), "SHARED");
        var linked = Files.createSymbolicLink(workspace.resolve("linked.txt"), linkedTo);
        var shared = Files.createLink(workspace.resolve("shared.txt"), sharedWith);
        var edited = Files.writeString(workspace.resolve("edited.txt"), "after");
        var deleted = workspace.resolve("deleted.txt");

        rollback(List.of(committed("Updated", linked, "planted()"), committed("Deleted", shared, "planted()"),
                committed("Updated", edited, "before"), committed("Deleted", deleted, "gone")));

        assertEquals("ORIGINAL", Files.readString(linkedTo));
        assertEquals("SHARED", Files.readString(sharedWith));
        assertTrue(Files.isSymbolicLink(linked));
        assertEquals("before", Files.readString(edited));
        assertEquals("gone", Files.readString(deleted));
    }

    /** One of {@code FsPatchApplier}'s committed operations, which only a failing patch's own run makes. */
    private static Object committed(String kind, Path path, String snapshot) throws ReflectiveOperationException {
        var make = Class.forName("tools.FsPatchApplier$CommittedOp$" + kind).getDeclaredConstructor(Path.class, String.class);
        make.setAccessible(true);
        return make.newInstance(path, snapshot);
    }

    private static void rollback(List<Object> committed) throws ReflectiveOperationException {
        var rollback = Class.forName("tools.FsPatchApplier").getDeclaredMethod("rollback", List.class);
        rollback.setAccessible(true);
        rollback.invoke(null, committed);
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
