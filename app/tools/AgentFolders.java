package tools;

import agents.DangerousActionGate;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import models.Agent;
import org.jspecify.annotations.Nullable;
import services.ConfigService;
import services.WorkspaceFiles;
import utils.SandboxHiddenRoots;
import utils.ToolErrorTemplates;
import utils.WorkspacePathGuard;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * The folders outside its workspace that the operator lets a custom agent work in (JF-1684), under
 * {@code agent.<name>.folders}. {@code exec}'s sandbox and the file tool both take them from here. Each entry is judged
 * at every use as it was when saved, since what a path leads to, or what lies in it, can change in between.
 */
public final class AgentFolders {

    private static final String PREFIX = "agent.";
    private static final String SUFFIX = ".folders";
    private static final String READ = "read";
    private static final String CHANGE = "change";

    private static final String MALFORMED =
            "The folders are a JSON list of {\"path\": \"…\", \"access\": \"read\" or \"change\"}.";

    private AgentFolders() {}

    /** A folder by its real path, which the agent may read, and change where {@code change} is set. */
    public record Folder(Path path, boolean change) {}

    private record Entry(String path, boolean change) {}

    /** {@link #listed} on the operator's own turn, and none on anyone else's. */
    static List<Folder> open(Agent agent) {
        var listed = listed(agent);
        return listed.isEmpty() || DangerousActionGate.onOperatorsTurn() ? listed : List.of();
    }

    /** The folders on {@code agent}'s list, for a subagent its root's, that can be opened now, an outer one ahead of an inner. */
    public static List<Folder> listed(Agent agent) {
        var owner = WorkspaceFiles.workspaceOwner(agent);
        if (owner.isMain()) return List.of();
        var entries = entries(ConfigService.get(PREFIX + owner.name + SUFFIX, ""));
        if (entries == null || entries.isEmpty()) return List.of();
        var home = System.getProperty("user.home", "");
        var folders = new ArrayList<Folder>();
        for (var entry : entries) {
            var real = HarnessSandbox.judgeAgentFolder(entry.path(), home).real();
            if (real != null) folders.add(new Folder(real, entry.change()));
        }
        return outerFirst(folders);
    }

    /** {@code folders} in the order a Linux sandbox has to mount them: a later mount covers what lies beneath it. */
    static List<Folder> outerFirst(List<Folder> folders) {
        return folders.stream().sorted(Comparator.comparingInt(f -> f.path().getNameCount())).toList();
    }

    /** What {@code agent}'s prompt says of its folders, one line each, or an empty text where it has none. */
    public static String promptLines(Agent agent) {
        return listed(agent).stream()
                .map(f -> "- %s (%s)\n".formatted(f.path(), f.change() ? "read and change" : "read only"))
                .collect(Collectors.joining());
    }

    /**
     * Where an absolute or home-relative {@code path} leads in a folder open to {@code agent}, or why it is refused there.
     * Null where it lies in none.
     */
    static FsGlobalPaths.@Nullable Resolution resolve(Agent agent, String path, boolean mutating) {
        if (!FsGlobalPaths.isGlobal(path)) return null;
        var written = SandboxHiddenRoots.lexical(FsGlobalPaths.expanded(path));
        if (written == null) return null;
        var open = open(agent);
        if (open.isEmpty()) return null;
        // A folder's own path is spelled as the disk lists it, and macOS opens a name in any letter case (JF-1685).
        var full = SandboxHiddenRoots.spelled(written);
        var holding = open.stream().filter(f -> full.startsWith(f.path())).toList();
        if (holding.isEmpty()) return null;
        var folder = holding.stream().filter(f -> f.change() || !mutating).findFirst().orElse(null);
        if (folder == null) return FsGlobalPaths.Resolution.refused(ToolErrorTemplates.fsFolderReadOnly(path));
        try {
            var target = WorkspacePathGuard.acquireContained(folder.path(), full.toString());
            // The guard follows a link that took the folder's own place since it was judged.
            if (target.startsWith(folder.path())) return FsGlobalPaths.Resolution.ok(target);
        } catch (SecurityException _) {
            // The guard's own message speaks of the workspace.
        }
        return FsGlobalPaths.Resolution.refused(ToolErrorTemplates.fsFolderLink(path));
    }

    /** Why a write of {@code value} under {@code key} is refused, or null when it is no agent's list or a good one. */
    public static @Nullable String rejectionFor(String key, String value) {
        if (!key.startsWith(PREFIX) || !key.endsWith(SUFFIX) || key.length() <= PREFIX.length() + SUFFIX.length()) return null;
        var agent = Agent.findByName(key.substring(PREFIX.length(), key.length() - SUFFIX.length()));
        if (agent == null || agent.isMain() || agent.parentAgent != null) {
            return "Only a custom agent has a list of folders. The Main Agent has the switch Allow global paths.";
        }
        return rejection(value, System.getProperty("user.home", ""));
    }

    /** Why {@code value} is no list an agent can have, or null. Public so a test can give a home folder of its own. */
    public static @Nullable String rejection(String value, String home) {
        var entries = entries(value);
        if (entries == null) return MALFORMED;
        var judged = new ArrayList<Folder>();
        for (var entry : entries) {
            var folder = HarnessSandbox.judgeAgentFolder(entry.path(), home);
            if (folder.refusal() != null) return folder.refusal();
            judged.add(new Folder(Objects.requireNonNull(folder.real()), entry.change()));
        }
        for (int i = 0; i < judged.size(); i++) {
            for (int j = 0; j < judged.size(); j++) {
                var inner = judged.get(i).path();
                var outer = judged.get(j);
                if (i == j || !inner.startsWith(outer.path())) continue;
                if (inner.equals(outer.path())) return "'%s' is on the list twice.".formatted(entries.get(i).path());
                if (outer.change()) {
                    return "'%s' is inside '%s', which the agent may already change. Remove one of the two."
                            .formatted(entries.get(i).path(), entries.get(j).path());
                }
            }
        }
        return null;
    }

    /** The entries of a stored list, none for a blank one, or null where it is no such list. */
    private static @Nullable List<Entry> entries(@Nullable String value) {
        if (value == null || value.isBlank()) return List.of();
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(value);
        } catch (JsonParseException _) {
            return null;
        }
        if (!(parsed instanceof JsonArray list)) return null;
        var entries = new ArrayList<Entry>();
        for (var element : list) {
            if (!element.isJsonObject()) return null;
            var path = text(element.getAsJsonObject().get("path"));
            var access = text(element.getAsJsonObject().get("access"));
            if (path == null || !READ.equals(access) && !CHANGE.equals(access)) return null;
            entries.add(new Entry(path.strip(), CHANGE.equals(access)));
        }
        return entries;
    }

    private static @Nullable String text(@Nullable JsonElement value) {
        return value instanceof JsonPrimitive primitive && primitive.isString() ? primitive.getAsString() : null;
    }
}
