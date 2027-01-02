package services.scrape;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.WorkspaceFiles;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The words a search of a scrape's page reads, in the file the scrape keeps of it (JF-1830). */
public final class ScrapePageText {

    /** What a JSON record says of the page, rather than how and where it was read. */
    private static final List<String> SAID_BY_THE_PAGE = List.of("content", "fields", "metadata");

    private ScrapePageText() {}

    /**
     * Null when the file is gone, or cannot be read as text, which is logged.
     *
     * @throws WorkspaceFiles.WorkspaceRefusedException for a workspace JClaw refuses
     */
    static @Nullable String of(String agentName, String path) {
        try {
            var content = ScrapeJobFiles.read(agentName, path);
            // By what it holds: a scrape that extracts fields keeps records under the name of the format it was asked for.
            return content == null || !content.startsWith("{") ? content : values(content);
        } catch (IOException e) {
            EventLogger.warn(ScrapeJobService.EVENT_CATEGORY, agentName, null,
                    "The scraped page %s cannot be searched: %s".formatted(path, e));
            return null;
        }
    }

    /** {@link #of} for a rebuild of the whole index, which one refused workspace must not end. */
    public static @Nullable String ofIndexed(String agentName, String path) {
        try {
            return of(agentName, path);
        } catch (WorkspaceFiles.WorkspaceRefusedException _) {
            return null;
        }
    }

    /** The texts in a page's JSON record, without the names and the punctuation around them; any other text as it is. */
    private static String values(String json) {
        try {
            var page = JsonParser.parseString(json).getAsJsonObject();
            if (!page.has("fetchedBy")) return json;
            return SAID_BY_THE_PAGE.stream().filter(page::has).map(page::get).flatMap(ScrapePageText::texts)
                    .collect(Collectors.joining("\n"));
        } catch (JsonParseException | IllegalStateException _) {
            return json;
        }
    }

    private static Stream<String> texts(JsonElement value) {
        if (value.isJsonObject()) return value.getAsJsonObject().asMap().values().stream().flatMap(ScrapePageText::texts);
        if (value.isJsonArray()) return value.getAsJsonArray().asList().stream().flatMap(ScrapePageText::texts);
        return value.isJsonNull() ? Stream.empty() : Stream.of(value.getAsString());
    }
}
