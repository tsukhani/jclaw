import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * A JPQL or SQL bulk delete skips {@code @PostRemove}, so the deleted rows' Lucene documents stay searchable
 * unless the code removes them (AGENTS.md Known pitfalls). Every file that bulk-deletes a search-indexed entity
 * removes as many document sets from that entity's index scope, through {@code LuceneIndexer.remove*} or an
 * {@code evict*} helper naming the scope, or {@code archunit_store/search-index-bulk-delete-sites} says why not.
 * A conversation's delete counts against its messages' scope, since the database cascades them.
 */
class SearchIndexBulkDeleteConformanceTest extends UnitTest {

    private static final Path STORE = Path.of(Play.applicationPath.getAbsolutePath(), "archunit_store",
            "search-index-bulk-delete-sites");
    private static final Pattern BULK_DELETE = Pattern.compile(
            "(?i)delete\\s+from\\s+(message|conversation|task_run_message|taskrunmessage|task|subagent_run|subagentrun|memory)\\b");
    private static final Pattern REMOVAL = Pattern.compile(
            "(?:LuceneIndexer\\.remove\\w*|evict\\w*)\\(\\s*(?:LuceneIndexer\\.)?Scope\\.(\\w+)");
    private static final Map<String, String> SCOPE = Map.of("message", "CONVERSATION_MESSAGE",
            "conversation", "CONVERSATION_MESSAGE", "task_run_message", "TASK_RUN_MESSAGE",
            "taskrunmessage", "TASK_RUN_MESSAGE", "task", "TASK", "subagent_run", "SUBAGENT_RUN",
            "subagentrun", "SUBAGENT_RUN", "memory", "MEMORY");

    @Test
    void everyBulkDeleteOfAnIndexedEntityRemovesItsDocumentsOrIsListedWithWhy() throws IOException {
        var stored = stored();
        var unremoved = new ArrayList<String>();
        shortfalls().forEach((site, missing) -> {
            if (missing > stored.getOrDefault(site, 0)) unremoved.add(site + " (" + missing + " without a removal)");
        });
        assertEquals(List.of(), unremoved, "these files bulk-delete search-indexed rows without removing their Lucene"
                + " documents, which stay searchable. Remove them after the commit, as AgentDeletionCascade's"
                + " evictAfterCommit does, or list the site in " + STORE.getFileName() + " with why they go some other way");
    }

    @Test
    void everyStoreLineCoversAShortfallTheScanStillFinds() throws IOException {
        var found = shortfalls();
        var stale = new ArrayList<String>();
        stored().forEach((site, count) -> {
            if (found.getOrDefault(site, 0) < count) stale.add(site + " (" + count + " listed)");
        });
        assertEquals(List.of(), stale, "these lines in " + STORE.getFileName()
                + " cover more than the scan finds: delete the line, or lower its count, by hand");
    }

    @Test
    void theScanStillFindsTheBulkDeletesItGuards() throws IOException {
        int sites = 0;
        for (var file : appSources()) sites += needed(source(file)).values().stream().mapToInt(Integer::intValue).sum();
        assertTrue(sites >= 12, "the scan must still find the bulk deletes it guards; it found " + sites
                + ". If a delete was removed, lower the floor to the count found; if the JPQL was respelled,"
                + " update BULK_DELETE to match it");
    }

    @Test
    void aBulkDeleteCountsAgainstItsScopeAndARemovalNamingTheScopeCoversIt() {
        var source = """
                em.createQuery("DELETE FROM Message m WHERE m.conversation.id = :c").executeUpdate();
                em.createQuery("DELETE FROM Conversation c WHERE c.id IN :ids").executeUpdate();
                em.createQuery("DELETE FROM MessageAttachment a").executeUpdate();
                em.createQuery("DELETE FROM Task t WHERE t.id IN :ids").executeUpdate();
                evictAndCommit(LuceneIndexer.Scope.CONVERSATION_MESSAGE, messageIds);
                // LuceneIndexer.removeAll(LuceneIndexer.Scope.TASK, ids);
                """;
        assertEquals(Map.of("CONVERSATION_MESSAGE", 1, "TASK", 1), shortfall(source));
    }

    /** Per {@code "file | scope"}, how many of the file's bulk deletes of that scope no removal names it for. */
    private static Map<String, Integer> shortfalls() throws IOException {
        var app = Path.of(Play.applicationPath.getAbsolutePath(), "app");
        var all = new TreeMap<String, Integer>();
        for (var file : appSources()) {
            var rel = app.relativize(file).toString();
            shortfall(source(file)).forEach((scope, missing) -> all.put(rel + " | " + scope, missing));
        }
        return all;
    }

    private static Map<String, Integer> shortfall(String source) {
        var stripped = ResourceLeakGateConformanceTest.withoutComments(source);
        var removed = new TreeMap<String, Integer>();
        var m = REMOVAL.matcher(stripped);
        while (m.find()) removed.merge(m.group(1), 1, Integer::sum);
        var missing = new TreeMap<String, Integer>();
        needed(stripped).forEach((scope, deletes) -> {
            int gap = deletes - removed.getOrDefault(scope, 0);
            if (gap > 0) missing.put(scope, gap);
        });
        return missing;
    }

    private static Map<String, Integer> needed(String source) {
        var needed = new TreeMap<String, Integer>();
        var m = BULK_DELETE.matcher(ResourceLeakGateConformanceTest.withoutComments(source));
        while (m.find()) needed.merge(SCOPE.get(m.group(1).toLowerCase(Locale.ROOT)), 1, Integer::sum);
        return needed;
    }

    private static List<Path> appSources() throws IOException {
        try (var files = Files.walk(Path.of(Play.applicationPath.getAbsolutePath(), "app"))) {
            return files.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static String source(Path file) throws IOException {
        return Files.readString(file);
    }

    private static Map<String, Integer> stored() throws IOException {
        var stored = new TreeMap<String, Integer>();
        for (var line : Files.readAllLines(STORE)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            var fields = line.split(" \\| ", 4);
            assertEquals(4, fields.length, "a store line needs file | scope | count | reason: " + line);
            assertTrue(!fields[3].isBlank(), "a store line needs its reason: " + line);
            stored.put(fields[0] + " | " + fields[1], Integer.parseInt(fields[2]));
        }
        return stored;
    }
}
