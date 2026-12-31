package services.factory;

import com.google.gson.annotations.SerializedName;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.factory.FactoryRepositories.Read;
import services.factory.FactoryRepositories.Repository;
import services.factory.FactoryRepositories.StoryKey;
import utils.AppClock;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Read-only view of the AFK factory on this machine (JCLAW-1391): whether it is installed and can
 * run here, the harness, gateway and sandboxes as launchd and Docker report them, the
 * {@code board.json} of each repository served, and the tail of one story log. Every probe goes through
 * {@link FactoryProcess#run} under {@link #PROBE_TIMEOUT}; a probe that fails or times out reports
 * {@link #UNKNOWN} rather than throwing.
 */
public final class FactoryStatus {

    public static final String UNKNOWN = "unknown";
    public static final String RUNNING = "running";
    public static final String STOPPED = "stopped";
    /** No gateway container exists. */
    public static final String ABSENT = "absent";

    public static final int LOG_TAIL_BYTES = 256 * 1024;
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(3);
    static final Duration CACHE_TTL = Duration.ofSeconds(5);

    static final String LAUNCH_AGENT = "com.jclaw.factory";
    static final String GATEWAY = "jclaw-factory-gateway";
    static final String SANDBOX_PREFIX = "sandcastle-";

    // The factory home's credential files: never served, whatever board.json lists.
    private static final Set<String> CREDENTIAL_FILES = Set.of(".env", "jira.env", "github.env", "settings.env");
    private static final Pattern LAUNCHD_PID = Pattern.compile("\"PID\"\\s*=\\s*(\\d+);");

    public record HarnessView(String state, @Nullable Long pid) {}

    public record GatewayView(String state) {}

    /** @param upTime Docker's status with its leading "Up " removed, e.g. "12 minutes" */
    public record SandboxView(String name, @Nullable String story, String upTime) {}

    public record BoardHarness(long pid, String startedAt, @Nullable String main) {}

    /** Named as in {@code settings.env}, on the wire as in board.json. */
    public record BoardSettings(@SerializedName(FactoryHome.KEY_MAX_PARALLEL) int maxParallel,
                                @SerializedName(FactoryHome.KEY_CPUS) int cpus,
                                @SerializedName(FactoryHome.KEY_POLL_SECONDS) int pollSeconds,
                                @SerializedName(FactoryHome.KEY_MODEL) String model) {}

    /**
     * One story as {@code .sandcastle/README.md}'s Board section defines it; state-specific fields are null otherwise.
     * {@code ticket}, {@code repository} and {@code url} are not in the file.
     *
     * @param key       unique across repositories; its branch and logs carry it
     * @param ticket    the key without the repository's name, as Jira has it, or {@code GH-15} for a GitHub issue
     * @param url       null when the ticket's address is not known
     * @param blockedBy the open blockers' keys of a waiting story; empty otherwise, and from a factory that predates it
     */
    public record BoardStory(String key, String ticket, String repository, @Nullable String url, String summary,
                             String source, boolean autoMerge, String state, String since, @Nullable String reason,
                             @Nullable String phase, @Nullable String phaseStartedAt, @Nullable String sha,
                             @Nullable String by, List<String> logs, List<String> blockedBy) {
        public BoardStory {
            // Gson builds records through this constructor and passes null for a missing member.
            blockedBy = blockedBy == null ? List.of() : blockedBy;
        }

        private BoardStory of(String repository, @Nullable String jira, @Nullable String github) {
            var ticket = StoryKey.of(key).ticket();
            return new BoardStory(key, ticket, repository, FactoryRepositories.url(ticket, jira, github), summary, source,
                    autoMerge, state, since, reason, phase, phaseStartedAt, sha, by, logs, blockedBy);
        }
    }

    /**
     * An open story the factory will not build that keeps a waiting story from starting; {@code reason} says why.
     *
     * @param repository the one its key names, which can be another than the board's; null when it names none
     */
    public record BoardBlocker(String key, String ticket, @Nullable String repository, @Nullable String summary,
                               @Nullable String status, @Nullable String reason, List<String> blockedBy) {
        public BoardBlocker {
            blockedBy = blockedBy == null ? List.of() : blockedBy;
        }

        private BoardBlocker named() {
            var split = StoryKey.of(key);
            return new BoardBlocker(key, split.ticket(), split.repository(), summary, status, reason, blockedBy);
        }
    }

    /** @param blockers empty from a factory that predates them */
    public record Board(int schema, String updatedAt, BoardHarness harness, @Nullable BoardSettings settings,
                        List<BoardStory> stories, List<BoardBlocker> blockers) implements FactoryRepositories.Versioned {
        public Board {
            blockers = blockers == null ? List.of() : blockers;
        }

        private Board with(List<BoardStory> stories, List<BoardBlocker> blockers) {
            return new Board(schema, updatedAt, harness, settings, stories, blockers);
        }
    }

    /**
     * A repository the factory serves, or one it refused.
     *
     * @param refused     why its entry or settings file was refused; null for one served
     * @param board       null when refused, or when its {@code board.json} is absent or unreadable
     * @param boardReason why one served has no board
     */
    public record RepositoryView(String name, @Nullable String refused, @Nullable Board board,
                                 @Nullable String boardReason) {}

    /**
     * @param sandboxes          null when Docker could not be asked
     * @param repositoriesReason why {@code served.json}, the list of repositories, could not be read
     */
    public record StatusView(boolean installed, boolean supported, @Nullable String reason, HarnessView harness,
                             GatewayView gateway, @Nullable List<SandboxView> sandboxes,
                             List<RepositoryView> repositories, @Nullable String repositoriesReason) {}

    /** @param modifiedAt the file's modification time; {@code truncated} when {@code text} is only its tail */
    public record LogView(String key, String file, long size, Instant modifiedAt, boolean truncated, String text) {}

    private record Probes(boolean supported, @Nullable String reason, HarnessView harness, GatewayView gateway,
                          @Nullable List<SandboxView> sandboxes) {}

    private record Cached(Probes probes, Instant at) {}

    private static @Nullable Cached cached;

    private FactoryStatus() {}

    /** The status with probes no older than {@link #CACHE_TTL}; the boards are read fresh. */
    public static StatusView current() {
        return current(System.getProperty("os.name", ""));
    }

    /** {@link #current()} as on a host whose {@code os.name} is {@code osName}. */
    public static StatusView current(String osName) {
        return assemble(cachedProbes(osName));
    }

    /** The status with fresh probes, as on a host whose {@code os.name} is {@code osName}. */
    public static StatusView read(String osName) {
        return assemble(probe(osName));
    }

    /** Drop the cached probes, so the next {@link #current()} asks launchd and Docker again. */
    public static synchronized void clearCache() {
        cached = null;
    }

    // Synchronized, so concurrent panel loads wait for one probe rather than each starting their own.
    private static synchronized Probes cachedProbes(String osName) {
        var now = AppClock.now();
        var c = cached;
        if (c != null && c.at().plus(CACHE_TTL).isAfter(now)) return c.probes();
        var fresh = probe(osName);
        cached = new Cached(fresh, now);
        return fresh;
    }

    private static StatusView assemble(Probes p) {
        var listing = FactoryRepositories.list();
        return new StatusView(installed(), p.supported(), p.reason(), p.harness(), p.gateway(), p.sandboxes(),
                repositories(listing.repositories()), listing.reason());
    }

    private static List<RepositoryView> repositories(List<Repository> listed) {
        var jira = FactoryRepositories.jira();
        var views = listed.stream().map(r -> view(r, jira)).toList();
        var stories = views.stream().map(RepositoryView::board).filter(Objects::nonNull)
                .flatMap(b -> b.stories().stream()).map(BoardStory::key).collect(Collectors.toUnmodifiableSet());
        return views.stream().map(v -> withoutBlockersAmong(stories, v)).toList();
    }

    private static RepositoryView view(Repository r, @Nullable String jira) {
        var file = r.board();
        if (file == null) return new RepositoryView(r.name(), r.refused(), null, null);
        var read = readBoard(file);
        var board = read.value();
        if (board == null) return new RepositoryView(r.name(), null, null, read.reason());
        var github = FactoryRepositories.github(r, board.stories().stream().map(BoardStory::key).toList());
        return new RepositoryView(r.name(), null, board.with(
                board.stories().stream().map(s -> s.of(r.name(), jira, github)).toList(),
                board.blockers().stream().map(BoardBlocker::named).toList()), null);
    }

    // A factory leaves out of `blockers` the stories of that board only, and another repository's is not outside either.
    private static RepositoryView withoutBlockersAmong(Set<String> stories, RepositoryView v) {
        var board = v.board();
        if (board == null) return v;
        var outside = board.blockers().stream().filter(b -> !stories.contains(b.key())).toList();
        return new RepositoryView(v.name(), null, board.with(board.stories(), outside), null);
    }

    /** The factory home exists and the checkout carries {@code .sandcastle/run.sh}. */
    public static boolean installed() {
        return Files.isDirectory(FactoryHome.home())
                && Files.isRegularFile(Play.applicationPath.toPath().resolve(".sandcastle").resolve("run.sh"));
    }

    private static Probes probe(String osName) {
        if (!osName.toLowerCase(Locale.ROOT).startsWith("mac")) {
            return new Probes(false, "The factory runs only on macOS; this host is " + osName + ".",
                    new HarnessView(STOPPED, null), new GatewayView(UNKNOWN), null);
        }
        var harness = probeHarness();
        var ps = FactoryProcess.run(List.of("docker", "ps", "-a", "--format", "{{.Names}}\t{{.State}}\t{{.Status}}"),
                PROBE_TIMEOUT);
        if (!ps.ok()) {
            return new Probes(false, dockerUnavailable(ps), harness, new GatewayView(UNKNOWN), null);
        }
        var gateway = ABSENT;
        var running = new ArrayList<String[]>();
        for (var line : ps.output().lines().toList()) {
            var cols = line.split("\t", -1);
            if (cols.length != 3) continue;
            if (isGateway(cols[0]) && !gateway.equals(RUNNING)) gateway = cols[1].isBlank() ? UNKNOWN : cols[1];
            if (cols[0].startsWith(SANDBOX_PREFIX) && cols[1].equals(RUNNING)) running.add(cols);
        }
        var stories = storiesOf(running.stream().map(c -> c[0]).toList());
        var sandboxes = running.stream()
                .map(cols -> new SandboxView(cols[0], stories.get(cols[0]), cols[2].replaceFirst("^Up ", ""))).toList();
        return new Probes(true, null, harness, new GatewayView(gateway), sandboxes);
    }

    // The factory that works several repositories gives each a gateway of its own, named after it.
    private static boolean isGateway(String container) {
        return container.equals(GATEWAY) || container.startsWith(GATEWAY + "-");
    }

    /**
     * Every gateway container, running or not. When Docker names none, the one of the factory that works JClaw alone, so
     * that a command on it fails with Docker's own reason.
     */
    public static List<String> gateways() {
        var ps = FactoryProcess.run(List.of("docker", "ps", "-a", "--format", "{{.Names}}"), PROBE_TIMEOUT);
        var found = ps.ok() ? ps.output().lines().filter(FactoryStatus::isGateway).toList() : List.<String>of();
        return found.isEmpty() ? List.of(GATEWAY) : found;
    }

    private static String dockerUnavailable(FactoryProcess.ExecResult ps) {
        if (ps.timedOut()) return "Docker did not answer within " + PROBE_TIMEOUT.toSeconds() + " s.";
        if (ps.exitCode() == -1) return "Docker is not installed or not on JClaw's PATH.";
        var first = ps.output().lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
        return "Docker is not available" + (first.isEmpty() ? "." : ": " + first);
    }

    // launchctl list exits non-zero for an agent that is not loaded, and omits PID for one loaded but not running.
    private static HarnessView probeHarness() {
        var res = FactoryProcess.run(List.of("launchctl", "list", LAUNCH_AGENT), PROBE_TIMEOUT);
        if (res.timedOut() || res.exitCode() == -1) return new HarnessView(UNKNOWN, null);
        if (res.exitCode() != 0) return new HarnessView(STOPPED, null);
        var m = LAUNCHD_PID.matcher(res.output());
        if (!m.find()) return new HarnessView(STOPPED, null);
        try {
            return new HarnessView(RUNNING, Long.parseLong(m.group(1)));
        } catch (NumberFormatException _) {
            return new HarnessView(UNKNOWN, null);
        }
    }

    // One docker inspect for every sandbox; a sandbox it cannot name maps to nothing.
    private static Map<String, String> storiesOf(List<String> names) {
        var out = new LinkedHashMap<String, String>();
        if (names.isEmpty()) return out;
        var command = new ArrayList<>(List.of("docker", "inspect", "--format",
                "{{.Name}}{{range .Mounts}}\t{{.Source}}{{end}}"));
        command.addAll(names);
        var res = FactoryProcess.run(command, PROBE_TIMEOUT);
        if (res.timedOut() || res.exitCode() == -1) return out;
        for (var line : res.output().lines().toList()) {
            var cols = line.split("\t");
            var name = cols[0].strip().replaceFirst("^/", "");
            if (!names.contains(name)) continue;
            var story = FactoryHome.storyFromMounts(String.join("\n", List.of(cols).subList(1, cols.length)));
            if (story != null) out.put(name, story);
        }
        return out;
    }

    private static Read<Board> readBoard(Path file) {
        var read = FactoryRepositories.read(file, Board.class);
        var board = read.value();
        if (board == null) return read;
        // Gson leaves a missing array null whatever the record declares.
        var stories = board.stories();
        if (stories == null || stories.stream().anyMatch(s -> s == null || s.key() == null || s.logs() == null)) {
            return new Read<>(null, "board.json has a story without a key or logs.");
        }
        if (board.blockers().stream().anyMatch(b -> b == null || b.key() == null)) {
            return new Read<>(null, "board.json has a blocker without a key.");
        }
        return read;
    }

    /**
     * The last {@link #LOG_TAIL_BYTES} of story {@code key}'s log {@code file}, or null when no
     * board lists such a story, or its board does not list {@code file} for it, or the name would
     * leave the logs directory or name a credential file.
     */
    public static @Nullable LogView log(String key, String file) throws IOException {
        if (!safeName(file)) return null;
        var logs = logsListing(key, file);
        if (logs == null) return null;
        var path = logs.resolve(file).normalize();
        if (!logs.normalize().equals(path.getParent())) return null;
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!path.toRealPath().startsWith(logs.toRealPath())) return null;

        try (SeekableByteChannel ch = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            var size = ch.size();
            var from = Math.max(0, size - LOG_TAIL_BYTES);
            var buf = ByteBuffer.allocate((int) (size - from));
            ch.position(from);
            // Up to the size seen at open: a log still growing keeps its later bytes for the next read.
            while (buf.hasRemaining()) {
                if (ch.read(buf) <= 0) break;
            }
            var bytes = buf.array();
            var start = 0;
            // The cut may land inside a UTF-8 character: skip its continuation bytes.
            while (from > 0 && start < buf.position() && (bytes[start] & 0xC0) == 0x80) start++;
            var text = new String(bytes, start, buf.position() - start, StandardCharsets.UTF_8);
            var modified = Files.getLastModifiedTime(path).toInstant();
            return new LogView(key, file, size, modified, from > 0, text);
        }
    }

    /** The logs directory of the repository whose board lists {@code file} for story {@code key}. */
    private static @Nullable Path logsListing(String key, String file) {
        for (var r : FactoryRepositories.list().repositories()) {
            var boardFile = r.board();
            if (boardFile == null) continue;
            var board = readBoard(boardFile).value();
            if (board != null && board.stories().stream().anyMatch(s -> s.key().equals(key) && s.logs().contains(file))) {
                return boardFile.resolveSibling("logs");
            }
        }
        return null;
    }

    /** A plain file name: no separator, no dot-segment or dotfile, not a credential file. */
    static boolean safeName(String file) {
        return !file.isEmpty() && !file.startsWith(".") && file.indexOf('/') < 0 && file.indexOf('\\') < 0
                && file.indexOf('\0') < 0 && !CREDENTIAL_FILES.contains(file);
    }
}
