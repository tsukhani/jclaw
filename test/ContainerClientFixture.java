import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Stands in for Docker's client: a program of that name, which writes a line to {@link #log} when it starts and one for
 * each request to end, and ends on the first unless told otherwise.
 */
final class ContainerClientFixture implements AutoCloseable {

    /**
     * {@code $2} requests end it, 0 for none, and given {@code $3} it prints that on each. Its helper ends first, as the
     * ssh does through which a client reaches a Docker on another host: one left paused would hold it.
     */
    private static final String CLIENT = """
            mkfifo "$1.in"
            exec 3<> "$1.in"
            head -n 1 "$1.in" > /dev/null &
            helper=$!
            asked=0
            ask() {
              asked=$((asked+1))
              [ -z "$3" ] || echo "$3"
              echo asked >> "$1"
              [ $asked = $2 ] && { echo end >&3; wait $helper; exit 0; }
            }
            trap 'ask "$@"' TERM
            echo started >> "$1"
            echo ready
            while :; do wait $helper; done
            """;

    private final Path folder;
    private final Path script;
    final Path program;
    final Path log;

    ContainerClientFixture() throws IOException {
        folder = Files.createTempDirectory("jclaw-container-client-");
        script = Files.writeString(folder.resolve("client.sh"), CLIENT);
        log = Files.createFile(folder.resolve("log"));
        program = folder.resolve("docker");
        // macOS names a program by the link it was started through and refuses a copy of its own; Linux names the file.
        if (OS.MAC.isCurrentOs()) Files.createSymbolicLink(program, Path.of("/bin/bash"));
        else Files.copy(Path.of("/bin/bash").toRealPath(), program);
    }

    /** The command of a client that ends on request {@code endsOn}, or on none for 0. */
    List<String> command(int endsOn) {
        return List.of(program.toString(), script.toString(), log.toString(), String.valueOf(endsOn));
    }

    /** {@link #command}, for a client that prints before it logs a request, and so ends unlogged once nobody reads it. */
    List<String> printingCommand(int endsOn) {
        return Stream.concat(command(endsOn).stream(), Stream.of("ending")).toList();
    }

    List<String> logged() throws IOException {
        return Files.readAllLines(log);
    }

    List<ProcessHandle> running() {
        return ProcessHandle.allProcesses()
                .filter(p -> p.info().arguments().filter(a -> List.of(a).contains(log.toString())).isPresent())
                .toList();
    }

    @Override
    public void close() throws IOException {
        running().forEach(ProcessHandle::destroyForcibly);
        for (var file : List.of(script, log, Path.of(log + ".in"), program, folder)) Files.deleteIfExists(file);
    }
}
