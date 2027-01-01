package services.factory;

import com.google.gson.JsonParseException;
import org.jspecify.annotations.Nullable;
import utils.Strings;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static utils.GsonHolder.GSON;

/**
 * The repositories whose boards the Software Factory page shows (JF-1765), and where a story's ticket is. The factory
 * lists them in {@code served.json}, whose shape is {@code ServedRepositories} in {@code .sandcastle/multi/contract.ts}.
 */
final class FactoryRepositories {

    static final int SCHEMA = 1;
    static final long MAX_BYTES = 4L * 1024 * 1024;

    // As multi/keys.ts splits one: a repository's name has no capital letter, and a ticket's key starts with one.
    private static final Pattern KEY = Pattern.compile("(?:([a-z][a-z0-9-]*)-)?([A-Z][A-Z0-9_]*-(\\d+))");
    private static final Pattern GITHUB_REPOSITORY = Pattern.compile("[\\w-]+/[\\w.-]+");
    private static final String GITHUB_KEY = "GH-";

    /** A file the factory writes for readers outside it. */
    interface Versioned {
        int schema();
    }

    /** {@code value} is null when the file could not be read, and {@code reason} says why. */
    record Read<T>(@Nullable T value, @Nullable String reason) {}

    /** @param repository {@code owner/name} on GitHub, null for a Jira source */
    record Tickets(@Nullable String repository) {}

    /** An entry of {@code served.json}: {@code board}, from the factory's home, or {@code refused}, the reason it has none. */
    private record Entry(@Nullable String name, @Nullable String board, @Nullable Tickets tickets,
                         @Nullable String refused) {}

    private record Served(int schema, @Nullable List<@Nullable Entry> repositories) implements Versioned {}

    /** @param board its board file, with its stories' logs beside it in {@code logs/}; null when {@code refused} */
    record Repository(String name, @Nullable String refused, @Nullable Path board, @Nullable Tickets tickets) {}

    /** @param reason why {@code served.json} could not be read, null when it was */
    record Listing(List<Repository> repositories, @Nullable String reason) {}

    /** A story's key split: {@code repository} is null when the key names none. */
    record StoryKey(@Nullable String repository, String ticket) {
        static StoryKey of(String key) {
            var m = KEY.matcher(key);
            return m.matches() ? new StoryKey(m.group(1), m.group(2)) : new StoryKey(null, key);
        }
    }

    private FactoryRepositories() {}

    /** The repositories {@code served.json} lists, in its order. */
    static Listing list() {
        var file = FactoryHome.servedFile();
        if (!Files.isRegularFile(file)) {
            return new Listing(List.of(), "The factory lists no repositories yet. If that does not change in a few minutes, press Run installer.");
        }
        var read = read(file, Served.class);
        var served = read.value();
        if (served == null) return new Listing(List.of(), read.reason());
        var entries = served.repositories();
        var out = new ArrayList<Repository>();
        for (var e : entries == null ? List.<@Nullable Entry>of() : entries) {
            if (e == null || e.name() == null || (e.board() == null && e.refused() == null)) {
                return new Listing(List.of(),
                        "served.json has a repository without a name, or with neither a board nor a reason.");
            }
            var board = e.refused() == null && e.board() != null ? FactoryHome.home().resolve(e.board()) : null;
            out.add(new Repository(e.name(), e.refused(), board, e.tickets()));
        }
        return new Listing(out, null);
    }

    static <T extends Versioned> Read<T> read(Path file, Class<T> type) {
        var name = file.getFileName();
        if (!Files.isRegularFile(file)) return new Read<>(null, "The factory has written no " + name + " yet.");
        String text;
        try {
            if (Files.size(file) > MAX_BYTES) {
                return new Read<>(null, name + " is larger than " + MAX_BYTES / (1024 * 1024) + " MB.");
            }
            text = Files.readString(file);
        } catch (IOException e) {
            return new Read<>(null, name + " could not be read: " + e.getMessage());
        }
        T value;
        try {
            value = GSON.fromJson(text, type);
        } catch (JsonParseException | IllegalStateException _) {
            return new Read<>(null, name + " is not valid JSON.");
        }
        if (value == null) return new Read<>(null, name + " is empty.");
        if (value.schema() != SCHEMA) {
            return new Read<>(null, name + " has schema " + value.schema() + "; JClaw reads schema " + SCHEMA + ".");
        }
        return new Read<>(value, null);
    }

    /** Where {@code ticket} is read, or null when that is not known. {@code github} is {@code owner/name}. */
    static @Nullable String url(String ticket, @Nullable String jira, @Nullable String github) {
        var m = KEY.matcher(ticket);
        if (!m.matches()) return null;
        if (!ticket.startsWith(GITHUB_KEY)) return jira == null ? null : jira + "/browse/" + ticket;
        return github == null || !GITHUB_REPOSITORY.matcher(github).matches()
                ? null : "https://github.com/" + github + "/issues/" + m.group(3);
    }

    /** The Jira every repository's Jira stories are on, or null when {@code jira.env} names none. */
    static @Nullable String jira() {
        var configured = env(FactoryHome.jiraEnvFile(), FactorySetup.KEY_JIRA_URL);
        if (configured == null || !FactorySetup.httpUrl(configured)) return null;
        try {
            var uri = new URI(configured);
            // Without the user name and password an address can carry.
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), Strings.trimTrailing(uri.getPath(), "/"),
                    null, null).toString();
        } catch (URISyntaxException _) {
            return null;
        }
    }

    private static @Nullable String env(Path file, String key) {
        try {
            var value = FactoryHome.readEnv(file).get(key);
            return value == null || value.isBlank() ? null : value.strip();
        } catch (IOException _) {
            return null;
        }
    }
}
