import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.WorkspaceFiles;
import services.WorkspaceFiles.WorkspaceEntry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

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

        var listing = WorkspaceFiles.listWorkspace(agentName);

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

        var notes = find(WorkspaceFiles.listWorkspace(agentName).entries(), "notes.md");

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

        var data = find(WorkspaceFiles.listWorkspace(agentName).entries(), "data");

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

        var entries = WorkspaceFiles.listWorkspace(agentName).entries();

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

        var entries = WorkspaceFiles.listWorkspace(agentName).entries();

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

        var names = WorkspaceFiles.listWorkspace(agentName).entries().stream()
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

        var listing = WorkspaceFiles.listWorkspace(agentName);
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

        var listing = WorkspaceFiles.listWorkspace(agentName);

        assertEquals(listing.total(), WorkspaceFiles.directorySizeBytes(root),
                "the section total and the dashboard figure count every entry once, symlinks unfollowed");
    }

    @Test
    void aWorkspaceThatWasNeverMaterializedListsAsEmpty() throws IOException {
        var listing = WorkspaceFiles.listWorkspace("jclaw1247-missing-" + System.nanoTime());
        assertEquals(0, listing.total());
        assertTrue(listing.entries().isEmpty());
    }
}
