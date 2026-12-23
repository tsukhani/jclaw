import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.WorkspaceFiles;
import services.WorkspaceFiles.WorkspaceEntry;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * JCLAW-1247: the attribute-only workspace listing. Runs against its own uniquely named
 * agent directory under {@code workspace-test}, which earlier classes in the JVM fill too.
 */
class WorkspaceListingTest extends UnitTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final long T1 = T0 + 1_000;
    private static final long T2 = T0 + 2_000;
    private static final long T3 = T0 + 3_000;

    private String agentName;
    private Path root;

    @BeforeEach
    void materialize() throws IOException {
        agentName = "jclaw1247-listing-" + System.nanoTime();
        root = WorkspaceFiles.workspacePath(agentName);
        Files.createDirectories(root);
    }

    @AfterEach
    void cleanUp() throws IOException {
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException _) { /* best-effort */ }
            });
        }
    }

    private void touch(String relative, long millis) throws IOException {
        Files.setLastModifiedTime(root.resolve(relative), FileTime.fromMillis(millis));
    }

    private static WorkspaceEntry find(List<WorkspaceEntry> entries, String name) {
        return entries.stream().filter(e -> e.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no entry named " + name + " in " + entries));
    }

    @Test
    void aggregatesFolderSizesAndTotalsFromAttributesOnly() throws IOException {
        Files.writeString(root.resolve("AGENT.md"), "12345");
        Files.createDirectories(root.resolve("data/nested"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.writeString(root.resolve("data/nested/a.bin"), "abc");

        var listing = WorkspaceFiles.listWorkspace(agentName, "", Set.of("data", "data/nested"));

        assertEquals(13, listing.total(), "total is the byte sum of every file under the root");
        var data = find(listing.entries(), "data");
        assertEquals("dir", data.kind());
        assertEquals(8, data.size(), "a folder's size aggregates its whole subtree");
        assertEquals("data", data.path());
        var nested = find(data.children(), "nested");
        assertEquals(3, nested.size());
        var aBin = find(nested.children(), "a.bin");
        assertEquals("data/nested/a.bin", aBin.path(), "paths are root-relative with forward slashes");
        assertEquals("file", aBin.kind());
        assertNull(aBin.children(), "a file carries no children");
    }

    @Test
    void aFileCarriesItsOwnLastModifiedTime() throws IOException {
        Files.writeString(root.resolve("notes.md"), "plain");
        touch("notes.md", T1);

        var notes = find(WorkspaceFiles.listWorkspace(agentName, "", Set.of()).entries(), "notes.md");

        assertEquals(T1, notes.modified());
    }

    @Test
    void aFolderCarriesTheNewestChangeAnywhereUnderIt() throws IOException {
        Files.createDirectories(root.resolve("data/nested"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.writeString(root.resolve("data/nested/a.bin"), "abc");
        touch("data/b.txt", T1);
        touch("data/nested/a.bin", T3);
        // After the writes, which move each folder's own time.
        touch("data/nested", T0);
        touch("data", T0);

        var data = find(WorkspaceFiles.listWorkspace(agentName, "", Set.of("data")).entries(), "data");

        assertEquals(T3, data.modified(), "a file two levels down is the folder's newest change");
        assertEquals(T3, find(data.children(), "nested").modified());
        assertEquals(T1, find(data.children(), "b.txt").modified());
    }

    @Test
    void aFolderWhoseOwnTimeIsNewestCarriesItsOwn() throws IOException {
        Files.createDirectories(root.resolve("data"));
        Files.createDirectories(root.resolve("empty"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        touch("data/b.txt", T1);
        touch("data", T2);
        touch("empty", T0);

        var entries = WorkspaceFiles.listWorkspace(agentName, "", Set.of()).entries();

        assertEquals(T2, find(entries, "data").modified(),
                "a folder's own time counts, as when an entry was deleted from it after its files changed");
        assertEquals(T0, find(entries, "empty").modified(), "an empty folder carries its own time");
    }

    @Test
    void marksOnlyTheRootStandingOrdersFilesProtected() throws IOException {
        Files.writeString(root.resolve("AGENT.md"), "root");
        Files.writeString(root.resolve("SOUL.md"), "root");
        Files.writeString(root.resolve("notes.md"), "plain");
        Files.createDirectories(root.resolve("sub"));
        Files.writeString(root.resolve("sub/AGENT.md"), "nested copy");

        var entries = WorkspaceFiles.listWorkspace(agentName, "", Set.of("sub")).entries();

        assertTrue(find(entries, "AGENT.md").isProtected());
        assertTrue(find(entries, "SOUL.md").isProtected());
        assertFalse(find(entries, "notes.md").isProtected());
        assertFalse(find(find(entries, "sub").children(), "AGENT.md").isProtected(),
                "the protected set is the five root files only");
    }

    @Test
    void listsDotfilesAndSortsFoldersFirst() throws IOException {
        Files.writeString(root.resolve("zeta.txt"), "z");
        Files.writeString(root.resolve(".env"), "secret");
        Files.createDirectories(root.resolve(".cache"));
        Files.createDirectories(root.resolve("alpha"));

        var names = WorkspaceFiles.listWorkspace(agentName, "", Set.of()).entries().stream()
                .map(WorkspaceEntry::name).toList();

        assertEquals(List.of(".cache", "alpha", ".env", "zeta.txt"), names,
                "dot entries are listed like any other; directories precede files");
    }

    @Test
    void neverFollowsSymlinks() throws IOException {
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        // A link out of the workspace is dropped by the guard; one inside is listed as a file
        // and not descended, so a self-referential tree cannot loop or double-count.
        Files.createSymbolicLink(root.resolve("escape"), root.toAbsolutePath().getParent());
        Files.createSymbolicLink(root.resolve("inner"), root.resolve("data"));

        var listing = WorkspaceFiles.listWorkspace(agentName, "", Set.of());
        var names = listing.entries().stream().map(WorkspaceEntry::name).toList();

        assertFalse(names.contains("escape"), "a symlink escaping the root is not listed: " + names);
        var inner = find(listing.entries(), "inner");
        assertEquals("file", inner.kind());
        assertNull(inner.children());
        var data = find(listing.entries(), "data");
        assertEquals(5, data.size(), "the real directory carries its one file's bytes");
        // A symlink's own size is the byte length of its target path, so it varies with the
        // checkout's location: pin the sum, which is what "counted once" actually means.
        assertEquals(data.size() + inner.size(), listing.total(),
                "the linked directory's bytes are counted once");
    }

    @Test
    void theDashboardWalkCountsByTheSameRuleAsTheListing() throws IOException {
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.writeString(root.resolve(".hidden"), "abc");
        Files.createSymbolicLink(root.resolve("inner"), root.resolve("data"));

        var listing = WorkspaceFiles.listWorkspace(agentName, "", Set.of());

        assertEquals(listing.total(), WorkspaceFiles.directorySizeBytes(root),
                "the section total and the dashboard figure count every entry once, symlinks unfollowed");
    }

    @Test
    void aWorkspaceThatWasNeverMaterializedListsAsEmpty() throws IOException {
        var listing = WorkspaceFiles.listWorkspace("jclaw1247-missing-" + System.nanoTime(), "", Set.of());
        assertEquals(0, listing.total());
        assertTrue(listing.entries().isEmpty());
    }

    @Test
    void aFolderNotOpenedCarriesItsWholeSubtreeSizeButNoChildren() throws IOException {
        Files.createDirectories(root.resolve("data/nested"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.writeString(root.resolve("data/nested/a.bin"), "abc");

        var data = find(WorkspaceFiles.listWorkspace(agentName, "", Set.of()).entries(), "data");

        assertEquals(8, data.size());
        assertNull(data.children(), "a folder the caller did not open is listed without its entries");
    }

    @Test
    void anOpenedFolderThatHoldsNothingListsAnEmptyList() throws IOException {
        Files.createDirectories(root.resolve("empty"));

        var empty = find(WorkspaceFiles.listWorkspace(agentName, "", Set.of("empty")).entries(), "empty");

        assertEquals(List.of(), empty.children());
    }

    @Test
    void aFolderIsListedOnItsOwnWithItsSubtreeAsTheTotal() throws IOException {
        Files.createDirectories(root.resolve("data/nested"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.writeString(root.resolve("data/nested/a.bin"), "abc");
        Files.writeString(root.resolve("AGENT.md"), "12345");

        var listing = WorkspaceFiles.listWorkspace(agentName, "data", Set.of());

        assertEquals(8, listing.total(), "the total is the listed folder's, not the workspace's");
        assertEquals(List.of("data/nested", "data/b.txt"), listing.entries().stream().map(WorkspaceEntry::path).toList());
        assertNull(find(listing.entries(), "nested").children());
        assertEquals(3, find(listing.entries(), "nested").size());
    }

    @Test
    void aFolderListedOnItsOwnMarksNothingProtected() throws IOException {
        Files.createDirectories(root.resolve("sub"));
        Files.writeString(root.resolve("sub/AGENT.md"), "nested copy");

        var entries = WorkspaceFiles.listWorkspace(agentName, "sub", Set.of()).entries();

        assertFalse(find(entries, "AGENT.md").isProtected(), "the protected set is the five root files only");
    }

    @Test
    void listingSomethingThatIsNoFolderIsNoSuchFile() throws IOException {
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.createSymbolicLink(root.resolve("inner"), root.resolve("data"));

        for (var folder : List.of("missing", "data/b.txt", "inner")) {
            var thrown = assertThrows(NoSuchFileException.class,
                    () -> WorkspaceFiles.listWorkspace(agentName, folder, Set.of()));
            assertEquals(folder, thrown.getFile(), "a link to a folder is listed as a file, so it is no folder either");
        }
    }

    @Test
    void listingAFolderOutsideTheWorkspaceIsRefused() throws IOException {
        Files.createSymbolicLink(root.resolve("escape"), root.toAbsolutePath().getParent());

        for (var folder : List.of("..", "data/../..", "escape")) {
            assertThrows(SecurityException.class, () -> WorkspaceFiles.listWorkspace(agentName, folder, Set.of()),
                    "refused: " + folder);
        }
    }

    @Test
    void aNestedSymlinkIsListedAsAFileOrDroppedWhenItEscapes() throws IOException {
        Files.createDirectories(root.resolve("data"));
        Files.createDirectories(root.resolve("notes"));
        Files.writeString(root.resolve("notes/n.txt"), "abcd");
        Files.createSymbolicLink(root.resolve("data/inner"), root.resolve("notes"));
        Files.createSymbolicLink(root.resolve("data/escape"), root.toAbsolutePath().getParent());

        var children = find(WorkspaceFiles.listWorkspace(agentName, "", Set.of("data")).entries(), "data").children();

        assertNotNull(children);
        assertEquals(List.of("inner"), children.stream().map(WorkspaceEntry::name).toList(),
                "the link out of the workspace is dropped");
        var inner = find(children, "inner");
        assertEquals("file", inner.kind());
        assertEquals(Files.readAttributes(root.resolve("data/inner"), BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).size(), inner.size(), "a link counts its own bytes, not its target's");
    }

    private long dataSizeAt(Instant at) throws IOException {
        var listing = AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC),
                () -> WorkspaceFiles.listWorkspace(agentName, "", Set.of()));
        return find(listing.entries(), "data").size();
    }

    @Test
    void aChangeMadeAroundJClawShowsOnceItsFolderIsRecounted() throws Exception {
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        var t0 = Instant.parse("2026-12-23T00:00:00Z");
        assertEquals(5L, dataSizeAt(t0));

        Files.writeString(root.resolve("data/c.txt"), "abc");

        assertEquals(5L, dataSizeAt(t0.plusSeconds(59)), "a count under a minute old is served as it is");
        assertEquals(5L, dataSizeAt(t0.plusSeconds(60)), "a minute-old count is served while its recount runs");
        AwaitFixture.await().untilAsserted(() -> assertEquals(8L, dataSizeAt(t0.plusSeconds(60))));
    }

    @Test
    void aDeleteOrAWriteThroughJClawShowsInTheFolderSizeAtOnce() throws Exception {
        Files.createDirectories(root.resolve("data/nested"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.writeString(root.resolve("data/nested/a.bin"), "abc");
        var t0 = Instant.parse("2026-12-23T00:00:00Z");
        assertEquals(8L, dataSizeAt(t0));

        assertEquals(WorkspaceFiles.DeleteOutcome.DELETED, WorkspaceFiles.deleteWorkspaceEntry(agentName, "data/b.txt"));
        assertEquals(3L, dataSizeAt(t0.plusSeconds(1)), "the delete dropped data's count");

        assertTrue(WorkspaceFiles.writeAgentFile(agentName, "data/nested/new.txt", "1234567"));
        assertEquals(10L, dataSizeAt(t0.plusSeconds(2)), "the write two folders down dropped data's count too");
    }

    @Test
    void aRowsListingLeavesFolderSizesTimesAndTheTotalUncounted() throws IOException {
        Files.writeString(root.resolve("AGENT.md"), "12345");
        Files.createDirectories(root.resolve("data/nested"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.writeString(root.resolve("data/nested/a.bin"), "abc");
        touch("data/b.txt", T1);

        var listing = WorkspaceFiles.listWorkspaceRows(agentName, "", Set.of("data"));

        assertNull(listing.total(), "the total needs every folder walked");
        var agentMd = find(listing.entries(), "AGENT.md");
        assertEquals(5L, agentMd.size());
        assertTrue(agentMd.isProtected());
        var data = find(listing.entries(), "data");
        assertNull(data.size(), "a folder's size needs its subtree walked");
        assertNull(data.modified(), "so does its newest change");
        assertNotNull(data.children());
        assertEquals(List.of("nested", "b.txt"), data.children().stream().map(WorkspaceEntry::name).toList(),
                "an open folder lists its entries, folders first");
        var bTxt = find(data.children(), "b.txt");
        assertEquals("data/b.txt", bTxt.path());
        assertEquals(5L, bTxt.size(), "a file carries its own size");
        assertEquals(T1, bTxt.modified(), "and its own time");
        var nested = find(data.children(), "nested");
        assertNull(nested.size());
        assertNull(nested.children(), "a folder that is not open comes without its entries");
    }

    @Test
    void aRowsListingNeverReadsAFolderThatIsNotOpen() throws IOException {
        Files.createDirectories(root.resolve("data/locked"));
        Files.writeString(root.resolve("data/locked/secret.txt"), "x");
        var locked = root.resolve("data/locked");
        var mode = Files.getPosixFilePermissions(locked);
        Files.setPosixFilePermissions(locked, Set.of());
        try {
            assumeFalse(Files.isReadable(locked), "this user reads a folder whatever its mode, as root does");
            assertThrows(IOException.class, () -> WorkspaceFiles.listWorkspace(agentName, "", Set.of()),
                    "the counted listing walks into the unreadable folder");

            var data = find(WorkspaceFiles.listWorkspaceRows(agentName, "", Set.of("data")).entries(), "data");

            assertNotNull(data.children());
            assertEquals(List.of("locked"), data.children().stream().map(WorkspaceEntry::name).toList());
            assertNull(find(data.children(), "locked").children());
        } finally {
            Files.setPosixFilePermissions(locked, mode);
        }
    }

    @Test
    void aRowsListingOfAFolderListsThatFolderAndRefusesWhatTheCountedOneRefuses() throws IOException {
        Files.createDirectories(root.resolve("data/nested"));
        Files.writeString(root.resolve("data/b.txt"), "hello");

        var listing = WorkspaceFiles.listWorkspaceRows(agentName, "data", Set.of());

        assertEquals(List.of("data/nested", "data/b.txt"), listing.entries().stream().map(WorkspaceEntry::path).toList());
        assertThrows(NoSuchFileException.class, () -> WorkspaceFiles.listWorkspaceRows(agentName, "missing", Set.of()));
        assertThrows(NoSuchFileException.class, () -> WorkspaceFiles.listWorkspaceRows(agentName, "data/b.txt", Set.of()),
                "a file is not a folder to list");
        assertThrows(SecurityException.class, () -> WorkspaceFiles.listWorkspaceRows(agentName, "../x", Set.of()));
    }

    @Test
    void aRowsListingOfAWorkspaceNeverMaterializedIsEmpty() throws IOException {
        var listing = WorkspaceFiles.listWorkspaceRows("jclaw1247-missing-" + System.nanoTime(), "", Set.of());

        assertEquals(0L, listing.total(), "an empty workspace's total is known without a walk");
        assertEquals(List.of(), listing.entries());
    }

    @Test
    void searchListsEachMatchUnderTheFoldersThatLeadToIt() throws IOException {
        Files.createDirectories(root.resolve("notes/deep"));
        Files.createDirectories(root.resolve("mdfolder"));
        Files.writeString(root.resolve("notes/todo.md"), "todo");
        Files.writeString(root.resolve("notes/other.txt"), "other");
        Files.writeString(root.resolve("notes/deep/plan.md"), "plan");
        Files.writeString(root.resolve("mdfolder/a.txt"), "a");
        Files.writeString(root.resolve("readme.txt"), "readme");

        var found = WorkspaceFiles.searchWorkspace(agentName, " MD ", 10);

        assertEquals(20, found.total(), "the total is the whole workspace's");
        assertEquals(3, found.matches());
        assertEquals(3, found.shown());
        assertEquals(List.of("mdfolder", "notes"), found.entries().stream().map(WorkspaceEntry::name).toList());
        assertEquals(List.of(), find(found.entries(), "mdfolder").children(),
                "a folder matching by its own name lists only its matching entries");
        var notes = find(found.entries(), "notes");
        assertEquals(13, notes.size(), "a folder's size still counts what did not match");
        assertNotNull(notes.children());
        assertEquals(List.of("notes/deep", "notes/todo.md"), notes.children().stream().map(WorkspaceEntry::path).toList());
        var deep = find(notes.children(), "deep");
        assertNotNull(deep.children());
        assertEquals(List.of("notes/deep/plan.md"), deep.children().stream().map(WorkspaceEntry::path).toList());
    }

    @Test
    void searchTakesMatchesUpToTheLimitAndCountsThemAll() throws IOException {
        for (var name : List.of("a.md", "b.md", "c.md")) Files.writeString(root.resolve(name), "x");

        var atLimit = WorkspaceFiles.searchWorkspace(agentName, "md", 3);
        var pastLimit = WorkspaceFiles.searchWorkspace(agentName, "md", 2);

        assertEquals(3, atLimit.entries().size());
        assertEquals(3, atLimit.shown());
        assertEquals(3, atLimit.matches());
        assertEquals(2, pastLimit.entries().size());
        assertEquals(2, pastLimit.shown());
        assertEquals(3, pastLimit.matches(), "matches past the limit are still counted");
    }

    @Test
    void searchMarksTheRootStandingOrdersFilesProtected() throws IOException {
        Files.createDirectories(root.resolve("sub"));
        Files.writeString(root.resolve("AGENT.md"), "root");
        Files.writeString(root.resolve("sub/AGENT.md"), "nested copy");

        var found = WorkspaceFiles.searchWorkspace(agentName, "agent", 10);

        assertTrue(find(found.entries(), "AGENT.md").isProtected());
        var sub = find(found.entries(), "sub").children();
        assertNotNull(sub);
        assertFalse(find(sub, "AGENT.md").isProtected());
    }

    @Test
    void searchNeverFollowsLinksAndDropsOnesThatEscape() throws IOException {
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/md.txt"), "hello");
        Files.createSymbolicLink(root.resolve("md-inner"), root.resolve("data"));
        Files.createSymbolicLink(root.resolve("md-escape"), root.toAbsolutePath().getParent());

        var found = WorkspaceFiles.searchWorkspace(agentName, "md", 10);

        assertEquals(List.of("data", "md-inner"), found.entries().stream().map(WorkspaceEntry::name).toList());
        assertEquals("file", find(found.entries(), "md-inner").kind());
        assertEquals(2, found.matches(), "the linked folder's file is found once, through the real folder");
    }

    @Test
    void searchOfAWorkspaceThatWasNeverMaterializedFindsNothing() throws IOException {
        var found = WorkspaceFiles.searchWorkspace("jclaw1247-missing-" + System.nanoTime(), "md", 10);

        assertEquals(0, found.total());
        assertEquals(0, found.matches());
        assertTrue(found.entries().isEmpty());
    }
}
