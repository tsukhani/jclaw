package services;

import com.google.gson.JsonParser;
import okhttp3.HttpUrl;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import play.Play;
import utils.HttpFactories;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Downloads a skill's files directly from a public GitHub repo into a staged
 * directory — no skills.sh / mastra-ai involvement (the catalog only points at
 * the repo; delivery is pure GitHub). Resolves the default branch, walks the
 * repo tree to locate the directory holding the skill's {@code SKILL.md}, and
 * downloads every file under it but the clutter {@link SkillVaultConverter}
 * leaves out, via {@code raw.githubusercontent.com}.
 *
 * <h2>Trust boundary</h2>
 * The {@code owner/repo/skillId} come from untrusted catalog rows, so the host
 * is pinned to GitHub (api + raw) and every write is path-contained via
 * {@link WorkspacePathGuard#resolveContained}. An optional
 * {@value #TOKEN_PROPERTY} raises the unauthenticated GitHub API rate limit.
 */
public final class GithubSkillFetcher {

    private static final String CATEGORY = "skills";
    private static final String API = "https://api.github.com";
    private static final String RAW = "https://raw.githubusercontent.com";
    private static final String TOKEN_PROPERTY = "jclaw.skills.catalog.github.token";
    /**
     * Optional base-URL overrides (test seam + GitHub Enterprise mirrors),
     * mirroring {@link ClawhubSkillFetcher}'s {@code BASE_URL_PROPERTY}
     * pattern. These come from operator config (application.conf), never from
     * the untrusted catalog rows, so the trust boundary above is unchanged —
     * absent config, the hosts stay pinned to github.com.
     */
    private static final String API_URL_PROPERTY = "jclaw.skills.catalog.github.api.url";
    private static final String RAW_URL_PROPERTY = "jclaw.skills.catalog.github.raw.url";
    private static final String SKILL_MD = "SKILL.md";
    private static final String KEY_DEFAULT_BRANCH = "default_branch";
    private static final int TIMEOUT_SECONDS = 60;
    /**
     * The most files, and bytes, one import fetches. Each file is one request, and a skill at a repository's root takes
     * the whole repository, so a large one would otherwise mean thousands of sequential downloads and reviewer batches.
     */
    static final int MAX_FILES = 500;
    static final long MAX_BYTES = 50L * 1024 * 1024;

    private GithubSkillFetcher() {}

    /**
     * {@code leftOut}: the repository clutter the fetch skipped, which the import's result names as left out;
     * {@code notFetched}: a warning for each file that could not be downloaded, which the skill imports without.
     */
    public record FetchResult(boolean ok, int fileCount, String message, List<SkillVaultConverter.LeftOut> leftOut,
                              List<String> notFetched) {

        FetchResult(boolean ok, int fileCount, String message) {
            this(ok, fileCount, message, List.of(), List.of());
        }
    }

    /**
     * Fetch {@code owner/repo}'s {@code skillId} skill into {@code stagedDir},
     * with SKILL.md at the staged root. Never throws — failures return
     * {@code ok=false} with a human-readable message.
     */
    public static FetchResult fetch(String owner, String repo, String skillId, Path stagedDir) {
        String branch;
        try {
            branch = defaultBranch(owner, repo);
        } catch (IOException e) {
            return new FetchResult(false, 0, "could not resolve repo " + owner + "/" + repo + ": " + e.getMessage());
        }

        List<Blob> tree;
        try {
            tree = repoBlobs(owner, repo, branch);
        } catch (IOException e) {
            return new FetchResult(false, 0, "could not read repo tree: " + e.getMessage());
        }

        var prefixOpt = locateSkillDir(tree.stream().map(Blob::path).toList(), skillId);
        if (prefixOpt.isEmpty()) {
            return new FetchResult(false, 0,
                    "could not find skill '%s' in %s/%s".formatted(skillId, owner, repo));
        }
        var prefix = prefixOpt.orElseThrow();

        // Clutter the converter would leave out is never fetched, and the limits are checked before the first request.
        var wanted = new ArrayList<Blob>();
        var leftOut = new LinkedHashMap<String, SkillVaultConverter.LeftOut>();
        long listedBytes = 0;
        for (var blob : tree) {
            if (!underPrefix(blob.path(), prefix)) continue;
            var clutter = SkillVaultConverter.leftOutAs(relativize(blob.path(), prefix));
            if (clutter != null) {
                leftOut.putIfAbsent(clutter.path(), clutter);
                continue;
            }
            wanted.add(blob);
            listedBytes += blob.size();
        }
        if (wanted.size() > MAX_FILES) {
            return new FetchResult(false, 0, "skill '%s' in %s/%s holds %d files, more than the %d an import takes"
                    .formatted(skillId, owner, repo, wanted.size(), MAX_FILES));
        }
        if (listedBytes > MAX_BYTES) return tooLarge(skillId, owner, repo);

        int n = 0;
        long fetchedBytes = 0;
        var notFetched = new ArrayList<String>();
        for (var blob : wanted) {
            var path = blob.path();
            var rel = relativize(path, prefix);
            try {
                var dest = WorkspacePathGuard.resolveContained(stagedDir, rel);
                if (dest == null) {
                    EventLogger.warn(CATEGORY, "Import: skipping path escaping staged dir: " + path);
                    continue;
                }
                // The tree's sizes are GitHub's word: what arrives is counted too, and no more than the rest of the
                // limit is read, so a file larger than the tree said is never held whole.
                var bytes = downloadRaw(owner, repo, branch, path, MAX_BYTES - fetchedBytes);
                if (bytes == null) return tooLarge(skillId, owner, repo);
                fetchedBytes += bytes.length;
                Files.createDirectories(dest.getParent());
                Files.write(dest, bytes);
                n++;
            } catch (IOException e) {
                EventLogger.warn(CATEGORY, "Import: failed to download %s: %s".formatted(path, e.getMessage()));
                notFetched.add(("%s could not be downloaded from GitHub (%s), so the skill was imported without it:"
                        + " import the skill again to try once more.").formatted(rel, e.getMessage()));
            }
        }
        if (n == 0) return new FetchResult(false, 0, "no files downloaded for skill '" + skillId + "'");
        return new FetchResult(true, n, "fetched %d files".formatted(n), List.copyOf(leftOut.values()),
                List.copyOf(notFetched));
    }

    private static FetchResult tooLarge(String skillId, String owner, String repo) {
        return new FetchResult(false, 0, "skill '%s' in %s/%s is larger than the %d MB an import takes"
                .formatted(skillId, owner, repo, MAX_BYTES / (1024 * 1024)));
    }

    // --- GitHub API ---

    private static String defaultBranch(String owner, String repo) throws IOException {
        var body = getString(apiBase() + "/repos/" + owner + "/" + repo);
        var json = JsonParser.parseString(body).getAsJsonObject();
        if (json.has(KEY_DEFAULT_BRANCH) && !json.get(KEY_DEFAULT_BRANCH).isJsonNull()) {
            return json.get(KEY_DEFAULT_BRANCH).getAsString();
        }
        return "main";
    }

    /** A file in the repository tree, with the size the tree gives it (0 when it gives none). */
    private record Blob(String path, long size) {}

    private static List<Blob> repoBlobs(String owner, String repo, String branch) throws IOException {
        var body = getString(apiBase() + "/repos/" + owner + "/" + repo + "/git/trees/" + branch + "?recursive=1");
        var json = JsonParser.parseString(body).getAsJsonObject();
        var out = new ArrayList<Blob>();
        if (json.has("tree") && json.get("tree").isJsonArray()) {
            for (var el : json.getAsJsonArray("tree")) {
                var node = el.getAsJsonObject();
                if (node.has("type") && "blob".equals(node.get("type").getAsString())
                        && node.has("path")) {
                    var size = node.has("size") && node.get("size").isJsonPrimitive() ? node.get("size").getAsLong() : 0L;
                    out.add(new Blob(node.get("path").getAsString(), Math.max(0, size)));
                }
            }
        }
        if (json.has("truncated") && json.get("truncated").getAsBoolean()) {
            EventLogger.warn(CATEGORY, "Import: repo tree for %s/%s is truncated; some files may be missing"
                    .formatted(owner, repo));
        }
        return out;
    }

    /**
     * Find the directory that holds the skill's SKILL.md. Prefers a directory
     * whose basename equals {@code skillId}; falls back to the sole SKILL.md when
     * the repo contains exactly one. Returns the dir prefix ("" = repo root), or
     * {@link Optional#empty()} when no SKILL.md matches.
     */
    static Optional<String> locateSkillDir(List<String> blobPaths, String skillId) {
        String onlySkillMd = null;
        int skillMdCount = 0;
        for (var path : blobPaths) {
            if (!isSkillMd(path)) continue;
            skillMdCount++;
            var dir = parentDir(path);
            if (basename(dir).equals(skillId)) return Optional.of(dir);
            onlySkillMd = dir;
        }
        return skillMdCount == 1 && onlySkillMd != null ? Optional.of(onlySkillMd) : Optional.empty();
    }

    private static boolean isSkillMd(String path) {
        return path.equals(SKILL_MD) || path.endsWith("/" + SKILL_MD);
    }

    /**
     * A skill at the repository's root is the whole repository (JF-410): its references, license and other folders
     * are part of it, and {@link SkillVaultConverter} sorts them into tools/ and references/.
     */
    private static boolean underPrefix(String path, String prefix) {
        if (prefix.isEmpty()) return true;
        return path.equals(prefix + "/" + SKILL_MD) || path.startsWith(prefix + "/");
    }

    private static String relativize(String path, String prefix) {
        return prefix.isEmpty() ? path : path.substring(prefix.length() + 1);
    }

    /** The file's bytes, or null when it is larger than {@code budget}, which is then all of it that was read. */
    private static byte @Nullable [] downloadRaw(String owner, String repo, String branch, String path, long budget)
            throws IOException {
        var call = HttpFactories.general().newCall(authorized(new Request.Builder().url(rawUrl(owner, repo, branch, path))
                .get()).build());
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try (var resp = call.execute()) {
            var rb = resp.body();
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code());
            }
            if (rb.contentLength() > budget) return null;
            try (var in = rb.byteStream()) {
                var bytes = in.readNBytes((int) Math.min(budget + 1, Integer.MAX_VALUE));
                return bytes.length > budget ? null : bytes;
            }
        }
    }

    /**
     * The raw URL of {@code path}, each of its segments encoded: a tree path is a file's name as written, so a
     * {@code #} or {@code ?} in it would otherwise end the path.
     */
    private static HttpUrl rawUrl(String owner, String repo, String branch, String path) throws IOException {
        var base = HttpUrl.parse(rawBase());
        if (base == null) throw new IOException("not a URL: " + rawBase());
        var url = base.newBuilder().addPathSegment(owner).addPathSegment(repo).addPathSegments(branch);
        for (var segment : path.split("/", -1)) url.addPathSegment(segment);
        return url.build();
    }

    private static String getString(String url) throws IOException {
        var call = HttpFactories.general().newCall(authorized(new Request.Builder().url(url).get()).build());
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try (var resp = call.execute()) {
            var rb = resp.body();
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code() + " for " + url);
            }
            return rb.string();
        }
    }

    private static String apiBase() {
        return baseOrDefault(API_URL_PROPERTY, API);
    }

    private static String rawBase() {
        return baseOrDefault(RAW_URL_PROPERTY, RAW);
    }

    private static String baseOrDefault(String property, String pinnedDefault) {
        var configured = Play.configuration.getProperty(property);
        return (configured == null || configured.isBlank()) ? pinnedDefault : configured.trim();
    }

    /** Attach a GitHub token when configured, to raise the API rate limit. */
    private static Request.Builder authorized(Request.Builder b) {
        var token = Play.configuration.getProperty(TOKEN_PROPERTY);
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "Bearer " + token.trim());
        }
        return b;
    }

    private static String parentDir(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i);
    }

    private static String basename(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }
}
