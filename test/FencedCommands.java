import play.Play;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Commands of a scratch install's agents, each of which can run on while a start or an installer changes that install (JF-1641). */
public final class FencedCommands {

    /** Who runs the command. {@link #NONE} is a shell of the operator's, with no sandbox around it. */
    public enum Fence { MAIN, MCP_SERVER, NONE }

    public static final List<Fence> FENCES = List.of(Fence.MAIN, Fence.MCP_SERVER);

    private FencedCommands() {}

    /** What {@code script} prints behind {@code fence}, its errors among it, and how it ends. */
    public static String outputOf(Path install, Fence fence, String script) throws Exception {
        var start = start(install, fence, script);
        return FolderMoveScripts.outputOf(start.argv(), start.environment());
    }

    /** Starts {@code before} behind {@code fence}, which then waits for a line, its {@code $folder}, and goes on with {@code after}. */
    public static Waiting waiting(Path install, Fence fence, String before, String after) throws Exception {
        var start = start(install, fence, before + "\necho ready\nread -r folder\nexport folder\n" + after);
        var process = FolderMoveScripts.builder(start.argv(), start.environment()).start();
        var out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        assertEquals("ready", out.readLine());
        return new Waiting(process, out);
    }

    /** A command that has started and changes nothing until {@link #changes} names a folder to it. */
    public record Waiting(Process process, BufferedReader out) {

        /** Gives the command {@code line}, and returns what it prints until it is {@code ready} for the next. */
        public String next(String line) throws IOException {
            var in = process.outputWriter(StandardCharsets.UTF_8);
            in.write(line + "\n");
            in.flush();
            var printed = new StringBuilder();
            for (var read = out.readLine(); !"ready".equals(read); read = out.readLine()) {
                assertNotNull(read, () -> "the command ended early: " + printed);
                printed.append(read).append('\n');
            }
            return printed.toString();
        }

        /** What the command prints once it has {@code folder}, and how it ends. */
        public String on(Path folder) throws Exception {
            try (var in = process.outputWriter(StandardCharsets.UTF_8)) {
                in.write(folder + "\n");
            }
            return out.lines().map(line -> line + "\n").collect(Collectors.joining()) + "exit " + process.waitFor();
        }
    }

    /** What {@link #changes} prints of {@code folder}, tried by a command that starts now. */
    public static String changing(Path install, Fence fence, Path scratch, Path folder) throws Exception {
        return waiting(install, fence, "", changes(scratch)).on(folder);
    }

    /**
     * Each change of the Java in {@code $folder}, tried in turn, one a line, none undone but the moves. A Java to put in
     * its place, and the second name its {@code java} would get, are made in {@code scratch}.
     */
    public static String changes(Path scratch) throws IOException {
        var plant = scratch.resolve("plant-" + UUID.randomUUID());
        Files.createDirectories(plant.resolve("bin"));
        JavaRuntimeScripts.executable(plant.resolve("bin/java"), "#!/bin/sh\necho planted\n");
        return """
                plant='%s' second='%s'
                export plant second
                java=$(cd "$folder" && find . -name java -type f | head -1)
                java="$folder/${java#./}"
                export java
                try() { if sh -c "$2" 2>/dev/null; then echo "$1: done"; else echo "$1: refused"; fi; }
                try 'write in its java' 'echo changed >> "$java"'
                try 'write in it by a second name' 'ln "$java" "$second" && echo changed >> "$second"'
                try 'change its mode' 'chmod 700 "$java"'
                try 'add a file' 'echo changed > "$folder/added"'
                try 'move it away' 'mv "$folder" "$folder.away" && mv "$folder.away" "$folder"'
                try 'move a folder in it' 'mv "${java%%/*}" "$folder/other" && mv "$folder/other" "${java%%/*}"'
                try 'remove its java' 'rm -f "$java"'
                try 'put another in its place' 'rm -rf "$folder"; mv "$plant" "$folder"'
                """.formatted(plant, scratch.resolve("second-" + UUID.randomUUID()));
    }

    /** What {@link #changes} prints where each ends in {@code outcome}, {@code refused} or {@code done}. */
    public static String every(String outcome) {
        return Stream.of("write in its java", "write in it by a second name", "change its mode", "add a file", "move it away",
                "move a folder in it", "remove its java", "put another in its place")
                .map(what -> what + ": " + outcome + "\n").collect(Collectors.joining()) + "exit 0";
    }

    private record Start(List<String> argv, Map<String, String> environment) {}

    private static Start start(Path install, Fence fence, String script) throws Exception {
        var argv = List.of("/bin/sh", "-c", script);
        var workspaces = install.resolve("workspace").toFile();
        var environment = SubprocessEnv.filteredHostEnv();
        return asJClawOf(install, () -> {
            var start = switch (fence) {
                case MAIN -> HarnessSandbox.wrapMainFence(argv, workspaces, environment);
                case MCP_SERVER -> HarnessSandbox.wrapMcpServer(argv, workspaces, List.of(), false, environment);
                case NONE -> null;
            };
            return start == null ? new Start(argv, environment) : new Start(start.argv(), start.environment());
        });
    }

    /** The folders in {@code install} whose files every sandbox hides, by the names JClaw has for them. */
    public static List<Path> hiddenIn(Path install) throws Exception {
        return asJClawOf(install, () -> SandboxHiddenRoots.secrets().stream().filter(folder -> folder.startsWith(install)).toList());
    }

    /** With the settings a new install has, where this suite's lead elsewhere. */
    private static <T> T asJClawOf(Path install, Callable<T> work) throws Exception {
        var checkout = Play.applicationPath;
        var settings = Map.of("jclaw.workspace.path", install.resolve("workspace").toString(), "jclaw.skills.keptPath", "data/skill-kept");
        var before = settings.keySet().stream().collect(Collectors.toUnmodifiableMap(key -> key, Play.configuration::getProperty));
        Play.applicationPath = install.toFile();
        settings.forEach(Play.configuration::setProperty);
        try {
            return work.call();
        } finally {
            Play.applicationPath = checkout;
            before.forEach(Play.configuration::setProperty);
        }
    }
}
