import models.Agent;
import play.Play;
import services.AgentService;
import services.WorkspaceFiles;
import utils.TestJvm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** A workspaces folder of the test's own, so the Main Agent's workspace can be a link there too. */
final class LinkedWorkspaceFixture implements AutoCloseable {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";

    private final List<Path> made = new ArrayList<>();
    private final String savedRoot = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
    private final String savedHome = System.getProperty("user.home");
    private Path workspaces;

    LinkedWorkspaceFixture() throws IOException {
        workspaces = keepWorkspacesIn(folderIn("tmp/test-linked-files").resolve("workspace"));
    }

    @Override
    public void close() throws IOException {
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedRoot);
        System.setProperty("user.home", savedHome);
        for (var folder : made) deleteTree(folder);
        rereadTheMainAgentsFiles();
    }

    Path workspaces() {
        return workspaces;
    }

    Path folderIn(String parent) throws IOException {
        var folder = Files.createDirectories(Play.applicationPath.toPath().resolve(parent)
                .resolve(TestJvm.number() + "-" + UUID.randomUUID())).toRealPath();
        made.add(folder);
        return folder;
    }

    Path keepWorkspacesIn(Path root) throws IOException {
        Files.createDirectories(root);
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, root.toString());
        workspaces = root.toRealPath();
        rereadTheMainAgentsFiles();
        return workspaces;
    }

    // JClaw keeps a file's text for 30 seconds under its agent's name, and every class's Main Agent has the same name:
    // without this, a class reads the SOUL.md another one left in the folder this fixture moved away from.
    private static void rereadTheMainAgentsFiles() {
        for (var file : WorkspaceFiles.PROTECTED_ROOT_FILES) {
            WorkspaceFiles.readWorkspaceFileFresh(Agent.MAIN_AGENT_NAME, file);
        }
    }

    /** Deletes a link as a link, never what it leads to. */
    static void deleteTree(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(folder)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** {@code folder} with a file to read in it, made if it is missing. */
    static Path holdingAKey(Path folder) throws IOException {
        Files.writeString(Files.createDirectories(folder).resolve("key.txt"), "jf1568-key\n");
        return folder;
    }

    /** Puts a link to {@code target} in place of the workspace named {@code agent}. */
    Path link(String agent, Path target) throws IOException {
        var workspace = workspaces.resolve(agent);
        deleteTree(workspace);
        return Files.createSymbolicLink(workspace, target);
    }

    static List<Path> filesIn(Path folder) throws IOException {
        try (var files = Files.walk(folder)) {
            return files.sorted().toList();
        }
    }

    static Agent custom(String name) {
        return AgentService.create(name, "openrouter", "gpt-4.1");
    }

    /** The Main Agent, unsaved: it is provisioned by code, and its id matches no row. */
    static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    static String into(Path link, Path hidden) {
        return link + ", the agent's workspace, leads through a link into " + hidden + ", which the agent may not read."
                + " Replace the link with a real folder";
    }

    static String intoAnothers(Path link, Path theirs, String owner) {
        return link + ", the agent's workspace, leads through a link into " + theirs + ", the workspace of the agent "
                + owner + ". Replace the link with a real folder";
    }

    static String outOrNowhere(Path link) {
        return link + ", the agent's workspace, is a link that leads out of the workspaces folder or nowhere."
                + " Replace the link with a real folder";
    }

    static String holding(Path link, Path behind, Path hidden) {
        return link + ", the agent's workspace, leads through a link to " + behind + ", and the agent may not read "
                + hidden + " in it. Replace the link with a real folder";
    }
}
