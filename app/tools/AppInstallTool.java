package tools;

import agents.ToolAction;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.LoosenedServerPrograms;
import models.Agent;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.CodingRunFolders;
import services.WorkspaceFiles;
import utils.GsonHolder;
import utils.JsonArgs;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * JCLAW-768: sandbox-safe lifecycle tool for hosted apps (the Apps page's
 * static sites under {@code public/apps/<slug>/}).
 *
 * <p>Agent filesystem tools are confined to the agent workspace by
 * {@link WorkspacePathGuard}, so they can neither read nor write
 * {@code public/apps/} — the app-creator skill's direct writes there always
 * "escape the workspace". This tool bridges the boundary: the agent builds an
 * app inside its own workspace (allowed), then this tool — running as trusted
 * JClaw code, not the sandboxed agent — copies between the workspace and
 * {@code public/apps/}. Every path is still containment-checked on both sides,
 * so the bridge never becomes an arbitrary-write hole.
 *
 * <p>One {@code action}:
 * <ul>
 *   <li>{@code stage} — {@code public/apps/<slug>/} → a coding-run folder in the workspace (for updates; idempotent);</li>
 *   <li>{@code validate} — check a built workspace app is well-formed, writing nothing;</li>
 *   <li>{@code install} — validate, then workspace → {@code public/apps/<slug>/} (clean replace).</li>
 * </ul>
 */
public class AppInstallTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = "app_install";

    /** Slug = the {@code public/apps/} directory name. Lowercase alnum + hyphen,
     *  starting alnum: no dots, slashes, or {@code ..}, so it can't traverse. */
    static final Pattern SLUG = Pattern.compile("^[a-z0-9][a-z0-9-]*$");

    private static final String PARAM_ACTION = "action";
    private static final String PARAM_SLUG = "slug";
    private static final String PARAM_SOURCE = "source"; // workspace dir for validate/install
    private static final String PARAM_DEST = "dest";     // workspace dir for stage
    private static final String PARAM_OVERWRITE = "overwrite";

    private static final String ACTION_STAGE = "stage";
    private static final String ACTION_VALIDATE = "validate";
    private static final String ACTION_INSTALL = "install";

    @Override public String name() { return TOOL_NAME; }

    @Override public String category() { return "Files"; }

    @Override public String icon() { return "folder"; }

    @Override public String summary() {
        return "Stage, validate, and install hosted apps between your workspace and public/apps/.";
    }

    @Override public String shortDescription() {
        return "Manage a hosted app's files: stage an installed app into your workspace, validate a built "
                + "app, and install it to public/apps/ so the Apps page serves it.";
    }

    @Override public List<ToolAction> actions() {
        return List.of(
                new ToolAction(ACTION_STAGE,
                        "Copy an installed app from public/apps/<slug>/ into a coding-run folder in your workspace to edit it (for updates)."),
                new ToolAction(ACTION_VALIDATE,
                        "Check that a built app in your workspace is well-formed (app.json + index.html, valid slug) without installing."),
                new ToolAction(ACTION_INSTALL,
                        "Install a built app from your workspace to public/apps/<slug>/ so the Apps page serves it."));
    }

    @Override public String description() {
        return """
                Manage the files of a hosted app (the Apps page's static sites under public/apps/<slug>/). \
                Your filesystem tools are confined to your workspace and cannot read or write public/apps/ — \
                this tool bridges the two, so build apps in your workspace, then install them here. One `action`:
                - `stage`: copy an already-installed app from public/apps/<slug>/ into your workspace, by default \
                at `coding/<slug>/<slug>/`, so it can be edited for an update. A runtime=acp spawn with \
                `folder: "<slug>"` then works beside those files. An existing copy is kept unless `overwrite` is true.
                - `validate`: check that the built app is well-formed — a parseable app.json with name and \
                version, an index.html, and a valid slug — without writing anything. The app is auto-located \
                (see install), so just pass the slug; the answer names the `source` and `version` it found.
                - `install`: validate, then publish the built app to public/apps/<slug>/, replacing any \
                existing app at that slug. The source is auto-located — whichever was written last of the \
                workspace-root `<slug>/` (direct build) and each `coding/<session>/<slug>/` (a runtime=acp harness \
                build lands there) — so just pass the slug; set `source` only to override. Refused when those files \
                are the installed app's own, unchanged. Hidden files and logs are not published, and `left_out` names \
                them. What coding runs left beside the app, their download caches and logs, is deleted. Returns \
                the /apps/<slug>/ url, the `local_url` the browser tool opens it at, the `version` installed and the \
                one it `replaced`.""";
    }

    @Override public Map<String, Object> parameters() {
        var props = new LinkedHashMap<String, Object>();
        props.put(PARAM_ACTION, Map.of(
                SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.ENUM, List.of(ACTION_STAGE, ACTION_VALIDATE, ACTION_INSTALL),
                SchemaKeys.DESCRIPTION,
                "stage (public/apps -> workspace), validate (check a built app), or install (workspace -> public/apps)."));
        props.put(PARAM_SLUG, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "App id under public/apps/. Lowercase letters, digits, and hyphens only."));
        props.put(PARAM_SOURCE, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Optional override for validate/install: workspace-relative directory holding the built app. Omit to auto-locate it (whichever was written last of the workspace-root <slug>/ and each coding/<session>/<slug>/ from a harness build)."));
        props.put(PARAM_DEST, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "For stage: workspace-relative directory to copy the app into. Defaults to coding/<slug>/<slug>."));
        props.put(PARAM_OVERWRITE, Map.of(SchemaKeys.TYPE, SchemaKeys.BOOLEAN,
                SchemaKeys.DESCRIPTION,
                "For stage: overwrite an existing workspace copy (default false — an existing copy is kept)."));
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, props,
                SchemaKeys.REQUIRED, List.of(PARAM_ACTION, PARAM_SLUG));
    }

    /** File I/O — not safe to race with other calls in the same round. */
    @Override public boolean parallelSafe() { return false; }

    @Override public String serializationGroup() { return ToolRegistry.WORKSPACE_GROUP; }

    /** JCLAW-773: {@code install} publishes agent-authored HTML/JS under {@code public/apps/},
     *  which {@code Application.appAsset} serves at {@code /apps/…} — the same origin as the
     *  cookie-authed SPA and {@code /api}, under no Content-Security-Policy — so it must route
     *  through {@link agents.DangerousActionGate} before an inbound-channel turn can reach it.
     *  {@code stage} and {@code validate} write nothing outside the agent's own workspace. */
    @Override
    public boolean dangerous(String argsJson) {
        if (argsJson == null) return false;
        try {
            var args = JsonParser.parseString(argsJson).getAsJsonObject();
            return ACTION_INSTALL.equals(JsonArgs.optString(args, PARAM_ACTION));
        } catch (RuntimeException _) {
            return false;   // malformed args never reach install()
        }
    }

    @Override
    public String execute(String argsJson, Agent agent) {
        if (agent == null) return err("no agent context.");
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        var action = JsonArgs.optString(args, PARAM_ACTION);
        var slug = JsonArgs.optString(args, PARAM_SLUG);
        if (slug == null || !SLUG.matcher(slug).matches()) {
            return err("'slug' must match ^[a-z0-9][a-z0-9-]*$ (got '" + slug + "').");
        }
        if (action == null) return err("'action' is required: stage, validate, or install.");
        return switch (action) {
            case ACTION_STAGE -> stage(args, slug, agent);
            case ACTION_VALIDATE -> validate(args, slug, agent);
            case ACTION_INSTALL -> install(args, slug, agent);
            default -> err("unknown action '" + action + "' — use stage, validate, or install.");
        };
    }

    // ---- actions -------------------------------------------------------------

    private static String validate(JsonObject args, String slug, Agent agent) {
        Path src = resolveBuildSource(args, slug, agent);
        if (src == null || !Files.isDirectory(src)) {
            return jsonValid(List.of("no built app found for slug '" + slug
                    + "' at the workspace root or under coding/ — build it first."), null, null);
        }
        var refusal = sourceRefusal(agent, src);
        if (refusal != null) return jsonValid(List.of(refusal), null, null);
        return jsonValid(validateBuiltApp(src), shown(agent, src), versionOf(src));
    }

    private static String install(JsonObject args, String slug, Agent agent) {
        Path src = resolveBuildSource(args, slug, agent);
        if (src == null || !Files.isDirectory(src)) {
            return err("no built app found for slug '" + slug
                    + "' at the workspace root or under coding/ — build it in your workspace first.");
        }
        var refusal = sourceRefusal(agent, src);
        if (refusal != null) return err(refusal);
        var issues = validateBuiltApp(src);
        if (!issues.isEmpty()) return err("built app is not well-formed: " + String.join("; ", issues));

        Path target = resolvePublicApp(slug);
        if (target == null) return err("slug '" + slug + "' resolves outside public/apps/.");
        try {
            var replaced = versionOf(target);
            if (sameFiles(src, target)) {
                return err("'%s' holds the files already installed at /apps/%s/ (version %s), so there is nothing to install. An update's new files are somewhere else, or were never written: look under coding/*/%s/ and pass that directory as 'source'."
                        .formatted(shown(agent, src), slug, replaced, slug));
            }
            deleteTree(target);            // clean replace so an update drops removed files
            // Creates public/apps/<slug> AND its parent public/apps/ when absent —
            // public/apps/ is gitignored runtime data that need not exist on a fresh checkout.
            Files.createDirectories(target);
            int files = copyTree(src, target, AppInstallTool::published);
            removeLeftoversBeside(src, agent);
            var payload = new LinkedHashMap<String, Object>();
            payload.put("installed", true);
            payload.put("slug", slug);
            payload.put("url", "/apps/" + slug + "/");
            payload.put("local_url", "http://127.0.0.1:" + Play.configuration.getProperty("http.port", "9000")
                    + "/apps/" + slug + "/");
            payload.put("files", files);
            payload.put("source", workspaceRelative(agent, src));   // where the app was found
            var version = versionOf(src);
            payload.put("version", version);
            if (replaced != null) payload.put("replaced", replaced);
            var leftOut = filesUnder(src, file -> !published(file)).stream().sorted().toList();
            if (!leftOut.isEmpty()) payload.put("left_out", leftOut);
            if (Objects.equals(version, replaced)) {
                payload.put("note", "These files differ from the ones they replaced but carry the same version:"
                        + " bump app.json's version and install again.");
            }
            return GsonHolder.GSON.toJson(payload, Map.class);
        } catch (IOException e) {
            return err("install failed: " + e.getMessage());
        }
    }

    private static String stage(JsonObject args, String slug, Agent agent) {
        Path appDir = resolvePublicApp(slug);
        if (appDir == null || !Files.isDirectory(appDir) || !isBuiltApp(appDir)) {
            return err("no installed app at public/apps/" + slug + "/.");
        }
        Path dest = resolveWorkspaceDir(stageDest(args, slug), agent);
        if (dest == null) return err("dest escapes your workspace.");
        if (WorkspacePathGuard.reachesSkillCredentials(WorkspaceFiles.workspacePath(agent.name), dest)) {
            return err("dest '" + shown(agent, dest) + "' would replace a skill's credentials or saved state;"
                    + " stage into a folder of its own.");
        }
        if (LoosenedServerPrograms.refusesReplacing(dest)) {
            return err("dest '" + shown(agent, dest) + "' holds a program an MCP server starts, which the operator lets"
                    + " do more than your own commands; stage into a folder of its own.");
        }
        boolean overwrite = JsonArgs.optBool(args, PARAM_OVERWRITE);
        boolean present = Files.isDirectory(dest);
        try {
            if (present && !overwrite) {
                return jsonStaged(slug, stageDest(args, slug), true);
            }
            if (present) deleteTree(dest);
            Files.createDirectories(dest);
            copyTree(appDir, dest, _ -> true);
            return jsonStaged(slug, stageDest(args, slug), false);
        } catch (IOException e) {
            return err("stage failed: " + e.getMessage());
        }
    }

    // ---- helpers -------------------------------------------------------------

    /** Resolve {@code public/apps/<slug>}, containment-checked. Null on escape.
     *  Read-only probe — never creates the directory. */
    static @Nullable Path resolvePublicApp(String slug) {
        return WorkspacePathGuard.resolveContained(publicAppsDir(), slug);
    }

    static Path publicAppsDir() {
        return Play.getFile("public/apps").toPath();
    }

    /** Where {@code stage} copies to: unless {@code dest} says, the app's place in the coding run folder named for it, so
     *  a run that works in that folder edits the app's own files (JF-1848). */
    private static String stageDest(JsonObject args, String slug) {
        var dest = JsonArgs.optString(args, PARAM_DEST);
        return dest == null || dest.isBlank() ? "coding/" + slug + "/" + slug : dest;
    }

    /** Resolve a workspace-relative dir inside the agent's workspace. Null when it escapes the workspace. */
    private static @Nullable Path resolveWorkspaceDir(String dir, Agent agent) {
        var workspace = WorkspaceFiles.workspacePath(agent.name);
        try {
            return WorkspaceFiles.acquireInWorkspace(workspace, dir);
        } catch (SecurityException _) {
            return null;
        }
    }

    /** Resolve the built-app source for validate/install. An explicit {@code source}
     *  arg is honored verbatim (containment-checked). Otherwise auto-locate the built
     *  app so the agent only has to pass the slug, however it was built: whichever was
     *  written last of the workspace-root {@code <slug>/} (direct build) and each
     *  {@code coding/<session>/<slug>/} — a {@code runtime=acp} harness runs in a
     *  per-session {@code coding/} workdir (JCLAW-666), so its output lands there,
     *  not at the workspace root. Neither place wins outright: an old copy at the root hid
     *  every later harness build (JF-1848). Returns {@code null} when nothing valid is found. */
    private static @Nullable Path resolveBuildSource(JsonObject args, String slug, Agent agent) {
        var workspace = WorkspaceFiles.workspacePath(agent.name);
        var explicit = JsonArgs.optString(args, PARAM_SOURCE);
        if (explicit != null && !explicit.isBlank()) {
            try {
                return WorkspaceFiles.acquireInWorkspace(workspace, explicit);
            } catch (SecurityException _) {
                return null;
            }
        }
        Path root;
        try {
            root = WorkspaceFiles.acquireInWorkspace(workspace, slug);
        } catch (SecurityException _) {
            return null;
        }
        var builds = new ArrayList<>(codingBuilds(workspace, slug));
        if (Files.isDirectory(root) && isBuiltApp(root)) builds.add(root);
        return builds.stream().max(Comparator.comparingLong(AppInstallTool::lastWritten)).orElse(null);
    }

    /** Every {@code coding/<session>/<slug>/} that is a well-formed built app. */
    private static List<Path> codingBuilds(Path workspace, String slug) {
        Path codingRoot;
        try {
            codingRoot = WorkspaceFiles.acquireInWorkspace(workspace, "coding");
        } catch (SecurityException _) {
            return List.of();
        }
        if (!Files.isDirectory(codingRoot)) return List.of();
        try (Stream<Path> sessions = Files.list(codingRoot)) {
            return sessions
                    .filter(Files::isDirectory)
                    .map(session -> session.resolve(slug))
                    .filter(p -> Files.isDirectory(p) && isBuiltApp(p))
                    .toList();
        } catch (IOException _) {
            return List.of();
        }
    }

    /** When the newest file under {@code dir} was written: a file edited in place leaves its directory's own time alone. */
    private static long lastWritten(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).mapToLong(AppInstallTool::mtime).max().orElse(0L);
        } catch (IOException | UncheckedIOException _) {
            return 0L;
        }
    }

    /** The version {@code dir}'s app.json names, or null where it has none that can be read. */
    private static @Nullable String versionOf(Path dir) {
        try {
            var m = JsonParser.parseString(Files.readString(dir.resolve("app.json"))).getAsJsonObject();
            return hasNonBlank(m, "version") ? m.get("version").getAsString() : null;
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    /** Whether an app's {@code file} is one a page can need: not a hidden one, as tools and systems leave, and not a log. */
    private static boolean published(Path file) {
        for (var part : file) {
            if (part.toString().startsWith(".")) return false;
        }
        return !CodingRunFolders.isLog(file);
    }

    /** Where {@code src} is a {@code coding/<folder>/<slug>/}, clears that folder of what its runs left beside the app. */
    private static void removeLeftoversBeside(Path src, Agent agent) {
        var run = src.getParent();
        var coding = resolveWorkspaceDir("coding", agent);
        if (run != null && coding != null && coding.equals(run.getParent())) CodingRunFolders.removeLeftovers(run);
    }

    /** Whether {@code a} and {@code b} publish the same files with the same contents; false where either is missing. */
    private static boolean sameFiles(Path a, Path b) throws IOException {
        if (!Files.isDirectory(a) || !Files.isDirectory(b)) return false;
        var files = filesUnder(a, AppInstallTool::published);
        if (!files.equals(filesUnder(b, AppInstallTool::published))) return false;
        for (var file : files) {
            if (Files.mismatch(a.resolve(file), b.resolve(file)) >= 0) return false;
        }
        return true;
    }

    private static Set<String> filesUnder(Path dir, Predicate<Path> taken) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).map(dir::relativize).filter(taken).map(Path::toString)
                    .collect(Collectors.toUnmodifiableSet());
        }
    }

    private static long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException _) {
            return 0L;
        }
    }

    /** {@link #workspaceRelative}, with the workspace root itself shown as {@code .}. */
    private static String shown(Agent agent, Path p) {
        var relative = workspaceRelative(agent, p);
        return relative.isEmpty() ? "." : relative;
    }

    /** The install source relative to the agent workspace (for the result payload). */
    private static String workspaceRelative(Agent agent, Path p) {
        try {
            return WorkspaceFiles.workspacePath(agent.name).relativize(p).toString();
        } catch (RuntimeException _) {
            return p.toString();
        }
    }

    static boolean isBuiltApp(Path dir) {
        return Files.isRegularFile(dir.resolve("app.json"))
                && Files.isRegularFile(dir.resolve("index.html"));
    }

    /** Empty list = well-formed. Checks the two required files plus a parseable
     *  app.json carrying non-blank name and version (what the Apps page reads). */
    static List<String> validateBuiltApp(Path dir) {
        var issues = new ArrayList<String>();
        if (!Files.isRegularFile(dir.resolve("index.html"))) issues.add("missing index.html");
        var appJson = dir.resolve("app.json");
        if (!Files.isRegularFile(appJson)) {
            issues.add("missing app.json");
            return issues;
        }
        try {
            var m = JsonParser.parseString(Files.readString(appJson)).getAsJsonObject();
            if (!hasNonBlank(m, "name")) issues.add("app.json is missing a non-empty 'name'");
            if (!hasNonBlank(m, "version")) issues.add("app.json is missing a non-empty 'version'");
        } catch (IOException | RuntimeException e) {
            issues.add("app.json is not valid JSON: " + e.getMessage());
        }
        return issues;
    }

    /** True when {@code m} carries a non-null, non-blank string value at {@code field}. */
    private static boolean hasNonBlank(JsonObject m, String field) {
        return m.has(field) && !m.get(field).isJsonNull() && !m.get(field).getAsString().isBlank();
    }

    /**
     * Why {@code src} is never published, or null (JF-322): it holds a skill's credentials or saved state, or it holds
     * a link, which {@link #copyTree} would publish as its target's contents, a skill's credentials or a file outside
     * the workspace alike.
     */
    private static @Nullable String sourceRefusal(Agent agent, Path src) {
        if (WorkspacePathGuard.reachesSkillCredentials(WorkspaceFiles.workspacePath(agent.name), src)) {
            return "'" + shown(agent, src) + "' holds a skill's credentials or saved state, which is never published.";
        }
        String link;
        try {
            link = firstLink(src);
        } catch (IOException e) {
            return "'" + shown(agent, src) + "' could not be checked for links ("
                    + e.getClass().getSimpleName() + ").";
        }
        if (link != null) {
            return "'" + link + "' is a link, and an app is published only as plain files: build the app into a folder"
                    + " without links.";
        }
        return null;
    }

    /** The first symbolic link or multi-link file under {@code dir}, relative to it, or null. */
    private static @Nullable String firstLink(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.toList()) {
                if (Files.isSymbolicLink(p)) return dir.relativize(p).toString();
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                        && Files.getAttribute(p, "unix:nlink", LinkOption.NOFOLLOW_LINKS) instanceof Number n
                        && n.intValue() > 1) {
                    return dir.relativize(p).toString();
                }
            }
        } catch (UnsupportedOperationException _) {
            // No unix:nlink on this file system: the symbolic-link check above still ran for what it walked.
            return null;
        }
        return null;
    }

    /** Copies the files of the {@code src} tree that {@code taken} lets through into {@code dst}; returns their count. */
    private static int copyTree(Path src, Path dst, Predicate<Path> taken) throws IOException {
        var files = filesUnder(src, taken);
        for (var file : files) {
            var target = dst.resolve(file);
            Files.createDirectories(target.getParent());
            Files.copy(src.resolve(file), target, StandardCopyOption.REPLACE_EXISTING);
        }
        return files.size();
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException _) {
                    // best-effort; a genuine failure resurfaces at the next createDirectories
                }
            });
        }
    }

    private static String jsonValid(List<String> issues, @Nullable String source, @Nullable String version) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("valid", issues.isEmpty());
        payload.put("issues", issues);
        if (source != null) payload.put("source", source);
        if (version != null) payload.put("version", version);
        return GsonHolder.GSON.toJson(payload, Map.class);
    }

    private static String jsonStaged(String slug, String dest, boolean alreadyPresent) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("staged", true);
        payload.put("slug", slug);
        payload.put("workspacePath", dest);
        payload.put("alreadyPresent", alreadyPresent);
        return GsonHolder.GSON.toJson(payload, Map.class);
    }

    private static String err(String msg) {
        return "Error: " + msg;
    }
}
