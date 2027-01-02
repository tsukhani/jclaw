import play.Play;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A write to the search index that fails as on a broken disk, and the timer that repairs what Lucene then closed. */
final class LuceneFaults {

    private LuceneFaults() {}

    /** Lucene closes {@code scope} over this write, and {@code meanwhile} runs while every write to it fails. */
    static void failAWrite(Scope scope, Runnable meanwhile) {
        outOfReach(scope, () -> {
            LuceneIndexer.upsert(scope, Long.MAX_VALUE, "never written");
            // A write after uncommitted ones only joins them in memory, so it takes a commit to reach the disk.
            LuceneIndexer.commit(scope);
        });
        if (!LuceneIndexer.closedByAFailure(scope)) throw new AssertionError(scope + " is still open");
        meanwhile.run();
    }

    /** Runs {@code body} while nothing can be written to the folder of {@code scope}. */
    static void outOfReach(Scope scope, Runnable body) {
        var folder = Path.of(Play.configuration.getProperty(LuceneIndexer.INDEX_PATH_PROPERTY), scope.dirName());
        var away = folder.resolveSibling(scope.dirName() + "-away");
        try {
            Files.move(folder, away);
            try {
                body.run();
            } finally {
                Files.move(away, folder);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** One run of the commit timer, on this thread. */
    static void tick() {
        try {
            var run = LuceneIndexer.class.getDeclaredMethod("commitAndRepair");
            run.setAccessible(true);
            run.invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
