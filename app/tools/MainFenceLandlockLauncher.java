package tools;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link MainFenceLandlock}'s step in Java, for a host with no Perl: the same arguments, messages and exit codes as its
 * Perl. It runs in a JVM of its own from a jar that holds this one class, so it uses the JDK alone and declares no other
 * class. The scopes hold for the thread that asked, and {@code execvp} from that thread leaves it the command's only one.
 */
@SuppressWarnings("java:S106") // the two streams are how a program of its own answers what started it
public final class MainFenceLandlockLauncher {

    private static final long CREATE_RULESET = 444;
    private static final long RESTRICT_SELF = 446;
    private static final long CLOSE_RANGE = 436;

    private static final int LANDLOCK_CREATE_RULESET_VERSION = 1;
    private static final int CLOSE_RANGE_CLOEXEC = 4;
    private static final int EINVAL = 22;

    /** {@code struct landlock_ruleset_attr}: the filesystem and network rights it handles, none here, then the scopes. */
    private static final long ATTR_BYTES = 24;
    private static final long SCOPED_OFFSET = 16;

    private final Arena arena;
    private final MemorySegment errno;
    private final MethodHandle syscall;
    private final MethodHandle execvp;
    private final MethodHandle strerror;

    private MainFenceLandlockLauncher(Arena arena) {
        var linker = Linker.nativeLinker();
        var libc = linker.defaultLookup();
        var capture = Linker.Option.captureCallState("errno");
        this.arena = arena;
        errno = arena.allocate(Linker.Option.captureStateLayout());
        syscall = linker.downcallHandle(libc.findOrThrow("syscall"),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG), capture, Linker.Option.firstVariadicArg(1));
        execvp = linker.downcallHandle(libc.findOrThrow("execvp"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS), capture);
        strerror = linker.downcallHandle(libc.findOrThrow("strerror"),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
    }

    @SuppressWarnings("java:S2096") // an uncaught failure ends the JVM non-zero with its trace, and starts nothing
    public static void main(String[] args) throws Throwable {
        try (var arena = Arena.ofConfined()) {
            System.exit(new MainFenceLandlockLauncher(arena).run(args));
        }
    }

    /** The exit code, where the step did not become the command. */
    private int run(String[] args) throws Throwable {
        var probing = args[0].equals("probe");
        var abi = call(CREATE_RULESET, 0, 0, LANDLOCK_CREATE_RULESET_VERSION);
        var tooOld = abi < 6 ? "its Landlock is ABI " + abi : "";
        var none = abi < 0 ? error() : tooOld;
        long scoped = 0;
        var taken = new ArrayList<String>();
        var missing = new ArrayList<String>();
        int at = 1;
        for (; !args[at].equals("--"); at++) {
            int eq = args[at].indexOf('=');
            var name = args[at].substring(0, eq);
            long bit = Long.parseLong(args[at].substring(eq + 1));
            if (none.isEmpty() && ruleset(bit) >= 0) {
                scoped |= bit;
                taken.add(name);
            } else if (!none.isEmpty() || errno() == EINVAL) {
                missing.add(name);
            } else {
                return refuse("the kernel refused " + name + ": " + error());
            }
        }
        if (!probing && !missing.isEmpty()) return refuse("the kernel no longer takes " + String.join(" ", missing));
        if (!taken.isEmpty()) {
            long fd = ruleset(scoped);
            if (fd < 0 || call(RESTRICT_SELF, fd, 0, 0) < 0) {
                return refuse("the kernel refused " + String.join(" ", taken) + ": " + error());
            }
        }
        if (probing) {
            System.out.println("landlock missing=" + String.join(",", missing) + " why=" + none);
            return 0;
        }
        return exec(args.length - at - 1);
    }

    private static int refuse(String why) {
        System.err.println("landlock: " + why + "; the command was not started");
        return 126;
    }

    private long ruleset(long scopes) throws Throwable {
        var attr = arena.allocate(ATTR_BYTES, Long.BYTES);
        attr.set(ValueLayout.JAVA_LONG, SCOPED_OFFSET, scopes);
        return call(CREATE_RULESET, attr.address(), ATTR_BYTES, 0);
    }

    private long call(long number, long first, long second, long third) throws Throwable {
        return (long) syscall.invokeExact(errno, number, first, second, third);
    }

    private int errno() {
        return errno.get(ValueLayout.JAVA_INT, 0);
    }

    private String error() throws Throwable {
        var text = (MemorySegment) strerror.invokeExact(errno());
        return text.reinterpret(Long.MAX_VALUE).getString(0);
    }

    /**
     * Becomes the command in the last {@code count} arguments, in the bytes the kernel holds them in: a {@code String}
     * has lost every character the locale's charset lacks. Descriptors the JVM opened are closed as it does.
     */
    private int exec(int count) throws Throwable {
        var line = Files.readAllBytes(Path.of("/proc/self/cmdline"));
        var starts = lastArguments(line, count);
        var text = arena.allocateFrom(ValueLayout.JAVA_BYTE, line);
        var argv = arena.allocate(ValueLayout.ADDRESS, count + 1L);
        for (int i = 0; i < count; i++) argv.setAtIndex(ValueLayout.ADDRESS, i, text.asSlice(starts.get(i)));
        var _ = call(CLOSE_RANGE, 3, 0xFFFFFFFFL, CLOSE_RANGE_CLOEXEC);
        var _ = (int) execvp.invokeExact(errno, argv.getAtIndex(ValueLayout.ADDRESS, 0), argv);
        var why = error();
        System.err.println(text.asSlice(starts.getFirst()).getString(0) + ": " + why);
        return 127;
    }

    /** Where each of the last {@code count} NUL-ended arguments of {@code line} starts. */
    private static List<Integer> lastArguments(byte[] line, int count) throws IOException {
        var starts = new ArrayList<Integer>();
        int start = 0;
        for (int i = 0; i < line.length; i++) {
            if (line[i] != 0) continue;
            starts.add(start);
            start = i + 1;
        }
        if (count < 1 || starts.size() < count) throw new IOException("/proc/self/cmdline holds " + starts.size() + " arguments");
        return starts.subList(starts.size() - count, starts.size());
    }
}
