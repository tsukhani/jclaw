package utils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Lists processes in one read of Linux's {@code /proc}. Java's own listing scans it again for as long as it has grown
 * since the scan before: a program that kept starting others held one listing for over 7 s, and with it a stop (JF-1769).
 */
public final class ProcessTable {

    private static final Path PROC = Path.of("/proc");
    private static final boolean LINUX = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux");
    private static final int PARENT = 1;
    private static final int STARTED = 19;

    private ProcessTable() {}

    /** A process as {@code /proc} lists it; {@code started} is in clock ticks since boot. */
    public record Row(long pid, long parent, long started) {}

    /** Every process this one may see. */
    public static List<ProcessHandle> all() {
        // Java's loop ends at once on macOS, whose scan is quicker than a start: 4 scans at most, at one start per ms.
        return LINUX ? handles(rows(PROC)) : ProcessHandle.allProcesses().toList();
    }

    /** All that {@code root} started, and all that those did, without {@code root}. */
    public static List<ProcessHandle> descendants(ProcessHandle root) {
        return LINUX ? handles(below(rows(PROC), root.pid())) : root.descendants().toList();
    }

    /** The processes {@code proc} lists; none when it cannot be read, so a stop still ends those it has found. */
    public static List<Row> rows(Path proc) {
        var rows = new ArrayList<Row>();
        try (var processes = Files.newDirectoryStream(proc, "[0-9]*")) {
            for (var process : processes) row(process).ifPresent(rows::add);
        } catch (IOException | DirectoryIteratorException _) {
            return rows;
        }
        return rows;
    }

    /** Those of {@code rows} below {@code root}, a parent ahead of its children. */
    public static List<Row> below(List<Row> rows, long root) {
        var children = rows.stream().collect(Collectors.groupingBy(Row::parent));
        var found = new LinkedHashSet<Row>();
        var next = new ArrayDeque<>(children.getOrDefault(root, List.of()));
        while (!next.isEmpty()) {
            var row = next.pollFirst();
            if (found.add(row)) next.addAll(children.getOrDefault(row.pid(), List.of()));
        }
        return List.copyOf(found);
    }

    private static List<ProcessHandle> handles(List<Row> rows) {
        return rows.stream().flatMap(row -> handle(row).stream()).toList();
    }

    /** Empty once the process has ended, also when its pid is another's by now, which started later. */
    private static Optional<ProcessHandle> handle(Row row) {
        return ProcessHandle.of(row.pid())
                .filter(_ -> row(PROC.resolve(String.valueOf(row.pid()))).filter(now -> now.started() == row.started()).isPresent());
    }

    private static Optional<Row> row(Path process) {
        try {
            var stat = Files.readString(process.resolve("stat"), StandardCharsets.ISO_8859_1);
            // Counted from the last parenthesis: the name ahead of it may hold spaces and parentheses of its own.
            var fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ", STARTED + 2);
            return Optional.of(new Row(Long.parseLong(process.getFileName().toString()), Long.parseLong(fields[PARENT]),
                    Long.parseLong(fields[STARTED])));
        } catch (IOException _) {
            return Optional.empty();
        }
    }
}
