package mcp;

import models.Agent;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import services.BackgroundProcesses;
import services.McpServerService;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Every stdio MCP server starts behind the Main Agent's fence (JF-396): JClaw's own folders hidden, its program files
 * read-only. The operator and the Main Agent both add servers, so an unfenced server would be the Main Agent's route
 * around its shell's fence (JF-325). Three operator-only settings loosen it for one server: {@link McpServer#runUnfenced},
 * for a server whose program cannot run inside a sandbox (on macOS, Chrome's own sandbox will not start inside
 * Seatbelt, measured on chrome-devtools), {@link McpServer#fenceReadable}, the files in JClaw's folders it may read, and
 * {@link McpServer#mayOpenApps}, LaunchServices on macOS for a server that opens an app or a sign-in page (JF-718).
 */
public final class McpServerFence {

    /** The file every stored credential is encrypted under: no server reads it, whoever lists it. */
    private static final String KEY_FILE = ".env";
    private static final String CERTS = "certs";

    /** How much of each process's command line a refusal names, as exec's own listing does. */
    private static final int PROCESS_LABEL_CHARS = 80;

    private McpServerFence() {}

    /**
     * The server's process as it is started: behind the fence with the server's read list, unless the operator runs it
     * without the fence. {@code env} is the server's configured environment; the start's environment goes over the
     * filtered host environment the transport begins with ({@link SubprocessEnv#apply(ProcessBuilder, Map)}).
     *
     * @throws HarnessSandbox.SandboxUnavailableException when no sandbox can start here, or as
     *         {@link HarnessSandbox.FenceHeldUpException} while a process does not answer the fence's scan, or as
     *         {@link HarnessSandbox.ProgramLockException} while a loosened server's folder cannot be protected, or as
     *         {@link HarnessSandbox.OwnFolderException} while the fence cannot cover one of JClaw's own; the server is then
     *         not started
     * @throws IllegalStateException on Linux, where {@link LoosenedServerPrograms#startRefusal} refuses a loosened
     *         server's start, and where the server's own package caches would go in a workspace JClaw refuses
     */
    public static HarnessSandbox.FencedStart start(McpServer server, List<String> argv, Map<String, String> env) {
        if (server.runUnfenced) {
            var whole = SubprocessEnv.filteredHostEnv();
            whole.putAll(env);
            requireStartable(server, argv, whole);
            return new HarnessSandbox.FencedStart(argv, env);
        }
        var whole = SubprocessEnv.filteredHostEnv();
        HarnessSandbox.ProgramLock programs;
        List<Path> ownFolders = List.of();
        if (loosened(server)) {
            var own = LoosenedServerPrograms.startFor(server);
            programs = own.lock();
            whole.putAll(own.runnerFiles());
            ownFolders = own.ownFolders();
        } else {
            // A server whose fence the operator has not loosened is one the Main Agent can start with a command of its own.
            programs = LoosenedServerPrograms.current();
            if (programs.ownCaches()) whole.putAll(ShellExecTool.fencedRunnerFiles(cachesFolder()));
        }
        whole.putAll(env);
        if (loosened(server)) requireStartable(server, argv, whole);
        try {
            return HarnessSandbox.wrapMcpServer(argv, WorkspaceFiles.workspaceRoot().toFile(), readableFor(server),
                    server.mayOpenApps, whole, programs, ownFolders);
        } catch (HarnessSandbox.FenceHeldUpException e) {
            // Not the advice below: run without the fence, the server could read the cookie the scan has yet to name.
            throw new HarnessSandbox.FenceHeldUpException(("The fence every STDIO server starts behind is held up: %s."
                    + " The server can start once that process answers.").formatted(e.getMessage()));
        } catch (HarnessSandbox.ProgramLockException e) {
            // Nor here: the folder is another server's, and this one starts behind the fence once it is changed.
            throw new HarnessSandbox.ProgramLockException(
                    "The fence every STDIO server starts behind cannot start: %s.".formatted(e.getMessage()));
        } catch (HarnessSandbox.OwnFolderException e) {
            // Nor here: without the fence the server could open that folder.
            throw new HarnessSandbox.OwnFolderException(
                    "The fence every STDIO server starts behind cannot start: %s.".formatted(e.getMessage()));
        } catch (HarnessSandbox.SandboxUnavailableException e) {
            throw new HarnessSandbox.SandboxUnavailableException(("The fence every STDIO server starts behind cannot start"
                    + " here: %s. JClaw starts this server only behind it, unless the operator switches Run without the"
                    + " fence on for it.").formatted(e.getMessage()));
        }
    }

    /**
     * The Main Agent's workspace, where a server keeps its package caches while a loosened one's are locked. Behind a link
     * JClaw refuses, another agent's commands could change what the server runs from there.
     */
    private static Path cachesFolder() {
        try {
            return WorkspaceFiles.workspacePath(Agent.MAIN_AGENT_NAME).toAbsolutePath().normalize();
        } catch (WorkspaceFiles.WorkspaceRefusedException e) {
            throw new IllegalStateException(("While a STDIO server with a loosened fence runs npx or uvx, this server keeps"
                    + " its package downloads in the Main Agent's workspace, and JClaw does not open that: %s.")
                    .formatted(e.getMessage()), e);
        }
    }

    /** {@code argv} as the loosened {@code server}'s start runs it, in its whole environment {@code env}. */
    private static void requireStartable(McpServer server, List<String> argv, Map<String, String> env) {
        if (argv.isEmpty()) return;
        LoosenedServerPrograms.requireStartable(server, new LoosenedServerPrograms.Start(argv.getFirst(),
                List.copyOf(argv.subList(1, argv.size())), env, server.runUnfenced));
    }

    /**
     * The server's listed files the fence opens, canonical: each still in one of JClaw's hidden folders, the key file
     * never. Checked again at every start, so a listed file since replaced by a link opens nothing it should not.
     */
    public static List<Path> readableFor(McpServer server) {
        var readable = new ArrayList<Path>();
        for (var listed : server.fenceReadableFiles()) {
            var canonical = SandboxHiddenRoots.canonical(listed);
            if (!isKeyFile(canonical) && inHiddenFolder(canonical)) readable.add(canonical);
        }
        return List.copyOf(readable);
    }

    /**
     * Why a request may not make {@code change} to {@code server}'s fence settings, or null when it may: only the
     * operator loosens or tightens the fence, so an {@code agentOriginated} change is refused, the Main Agent's
     * included. An unchanged echo, or a field left out, changes nothing.
     */
    public static @Nullable String changeRefusal(boolean agentOriginated, McpServer server, Change change) {
        if (!agentOriginated || !change.changes(server)) return null;
        return "runUnfenced, fenceReadable and mayOpenApps are operator-only: they loosen the fence every stdio server"
                + " starts behind, the same fence the Main Agent's own commands run behind.";
    }

    /** The fence settings a request carries; null for one it leaves as it is. */
    public record Change(@Nullable Boolean runUnfenced, @Nullable List<String> fenceReadable,
                         @Nullable Boolean mayOpenApps) {

        public boolean changes(McpServer server) {
            return runUnfenced != null && runUnfenced != server.runUnfenced
                    || fenceReadable != null && !fenceReadable.equals(server.fenceReadableFiles())
                    || mayOpenApps != null && mayOpenApps != server.mayOpenApps;
        }

        public boolean loosensAny() {
            return Boolean.TRUE.equals(runUnfenced) || fenceReadable != null && !fenceReadable.isEmpty()
                    || Boolean.TRUE.equals(mayOpenApps);
        }

        public void applyTo(McpServer server) {
            if (runUnfenced != null) server.runUnfenced = runUnfenced;
            if (fenceReadable != null) {
                server.fenceReadable = fenceReadable.isEmpty() ? null : String.join("\n", fenceReadable);
            }
            if (mayOpenApps != null) server.mayOpenApps = mayOpenApps;
        }
    }

    /** Whether the operator has loosened {@code server}'s fence in any of the three ways only the operator may. */
    public static boolean loosened(McpServer server) {
        return server.runUnfenced || server.mayOpenApps || !server.fenceReadableFiles().isEmpty();
    }

    /**
     * Why a request may not change how {@code server} starts, its transport, command, arguments or environment, or null
     * when it may. While the server runs without the fence or may read files in JClaw's own folders, any of them could
     * run code that copies those files out, and a Google service account's key acts as any user in its domain. While
     * it may open apps, any of them could have LaunchServices start a program, which runs outside the fence.
     */
    public static @Nullable String startChangeRefusal(boolean agentOriginated, McpServer server) {
        if (!agentOriginated) return null;
        String loosened;
        String reaches;
        if (server.runUnfenced || !server.fenceReadableFiles().isEmpty()) {
            loosened = server.runUnfenced ? "runs without the fence" : "may read files in JClaw's own folders";
            reaches = "reads what the fence keeps from the Main Agent";
        } else if (server.mayOpenApps) {
            loosened = "may open apps";
            reaches = "opens a program outside the fence";
        } else {
            return null;
        }
        return ("MCP server '%s' %s, so only the operator may change its transport, command, arguments or environment:"
                + " any of them could run code that %s.").formatted(server.name, loosened, reaches);
    }

    /** A stdio server's three loosenings and its start as a save found them, for {@link #loosens}. */
    public record Looseness(boolean runUnfenced, boolean mayOpenApps, Set<String> readable,
                            McpServerService.TransportConfig start) {
        public static Looseness of(McpServer server) {
            return new Looseness(server.runUnfenced, server.mayOpenApps, Set.copyOf(server.fenceReadableFiles()),
                    McpServerService.explodeConfigJson(server.transport, server.configJson));
        }
    }

    /**
     * Whether a save that takes a server from {@code before}, null for a new one, to {@code after} loosens its fence: it
     * turns on running without the fence or opening apps, adds a file the server may read, or changes how a loosened
     * server starts. An unchanged echo loosens nothing.
     */
    public static boolean loosens(@Nullable Looseness before, McpServer after) {
        if (!loosened(after)) return false;
        if (before == null) return true;
        var now = Looseness.of(after);
        return now.runUnfenced() && !before.runUnfenced() || now.mayOpenApps() && !before.mayOpenApps()
                || !before.readable().containsAll(now.readable()) || !now.start().equals(before.start());
    }

    /**
     * Why the operator's save that {@link #loosens} server {@code name} is refused, or null: an agent's commands left a
     * process running, such as a background command or a tmux server, which started behind a sandbox that did not lock
     * what the save does, so it could still change it. The operator ruled (JF-799) that the save waits until they stop
     * each, so each is named with the agent whose commands left it, the Main Agent's first. Every root agent counts, as
     * a subagent works in its root's workspace: the Main Agent's commands under {@code shell.sandbox} and a custom
     * agent's take the lock too (JF-791), and on macOS they also write the shared temp folders, so a lock outside their
     * workspace binds them as well. Where the listing cannot be whole, lsof failing to start or outlasting its timeout,
     * the save is refused too, as it could miss one.
     */
    public static @Nullable String runningProcessesRefusal(String name) {
        var agents = new ArrayList<Agent>();
        for (Object agent : Agent.find("parentAgent is null").fetch()) agents.add((Agent) agent);
        var running = BackgroundProcesses.listWhole(agents);
        if (running == null) {
            return ("MCP server '%s' is not saved: JClaw could not list the programs agents' commands left running, and"
                    + " one that started behind a sandbox that does not keep what this save would let the server start"
                    + " from changing could still change it. Save again in a moment.").formatted(name);
        }
        if (running.isEmpty()) return null;
        var byAgent = new TreeMap<String, List<String>>(Comparator.comparing((String agent) -> !agent.equals(
                Agent.MAIN_AGENT_NAME)).thenComparing(Comparator.naturalOrder()));
        for (var entry : running) {
            byAgent.computeIfAbsent(entry.agentName(), _ -> new ArrayList<>()).add(entry.label(PROCESS_LABEL_CHARS));
        }
        var left = byAgent.entrySet().stream().map(e -> "%s left %s running".formatted(
                e.getKey().equals(Agent.MAIN_AGENT_NAME) ? "the Main Agent's commands"
                        : "the commands of agent '%s'".formatted(e.getKey()), listed(e.getValue()))).toList();
        var one = running.size() == 1;
        return ("MCP server '%s' is not saved: %s, which started behind a sandbox that does not keep what this save"
                + " would let the server start from changing, so %s could still change it. Stop %s under Running in the"
                + " background in Settings > Shell Execution, then save again.")
                .formatted(name, listed(left), one ? "it" : "they", one ? "it" : "them");
    }

    private static String listed(List<String> items) {
        return items.size() == 1 ? items.getFirst()
                : String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.getLast();
    }

    /** {@code paths} as stored: stripped, blank ones left out, each once, in the order given. */
    public static List<String> normalize(List<String> paths) {
        var out = new LinkedHashSet<String>();
        for (var p : paths) {
            if (p != null && !p.isBlank()) out.add(p.strip());
        }
        return List.copyOf(out);
    }

    /** Why {@code path} cannot be on a server's read list, or null when it can. */
    public static @Nullable String readableRejection(String path) {
        var p = Path.of(path);
        if (!p.isAbsolute()) return "'%s' is not an absolute path: give the file's full path.".formatted(path);
        var canonical = SandboxHiddenRoots.canonical(p);
        if (isKeyFile(canonical)) {
            return "'%s' holds the key every stored credential is encrypted under, so no MCP server may read it."
                    .formatted(path);
        }
        if (!inHiddenFolder(canonical)) {
            return ("'%s' is not in one of JClaw's own folders (data/, certs/, logs/ or the kept skill files), which"
                    + " every stdio server can already read: leave it off the list.").formatted(path);
        }
        if (!Files.isRegularFile(canonical)) return "'%s' is not a file: list each file the server reads.".formatted(path);
        return null;
    }

    private static boolean inHiddenFolder(Path canonical) {
        return HarnessSandbox.MainFence.current(WorkspaceFiles.workspaceRoot().toFile()).hidden().stream()
                .anyMatch(canonical::startsWith);
    }

    private static boolean isKeyFile(Path canonical) {
        var parent = canonical.getParent();
        return canonical.getFileName() != null && canonical.getFileName().toString().equals(KEY_FILE)
                && parent != null && parent.getFileName() != null && parent.getFileName().toString().equals(CERTS)
                && SandboxHiddenRoots.current().contains(parent);
    }
}
