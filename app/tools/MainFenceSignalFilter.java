package tools;

import org.jspecify.annotations.Nullable;
import play.Play;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The seccomp program bwrap loads into the Main Agent's fence on Linux (JF-686), as the classic BPF its
 * {@code --seccomp} reads. Once the socket the fence covers is removed, a SIGQUIT has HotSpot bind a new one, so the
 * program refuses with EPERM a SIGQUIT to JClaw's pid, its process group, the caller's group (JClaw's: nothing starts
 * the fence in a session of its own) or every process. A SIGQUIT to any other process by {@code kill}, {@code tgkill},
 * {@code rt_sigqueueinfo} or {@code rt_tgsigqueueinfo} goes through, so the fenced command still attaches to every
 * other JVM, which jcmd signals by {@code kill}. Where the program cannot tell JClaw's target from another's, a
 * SIGQUIT is refused whoever it targets: {@code tkill} names a thread, and HotSpot's VM Thread, whose id is not the
 * pid, starts the listener on one (JF-706); a pidfd or a descriptor's I/O signal names it where the program cannot
 * see. So musl's {@code raise()} and {@code pthread_kill()}, which call {@code tkill}, fail with EPERM for a SIGQUIT a
 * fenced program sends itself (inferred from musl's source). Every {@code TIOCSTI} is refused, whatever it types: the
 * character, which a terminal turns into a SIGQUIT for its foreground group, sits behind a pointer the program cannot
 * read.
 *
 * <p>Left open by the operator's ruling (JF-706): {@code kill} and {@code rt_sigqueueinfo} take the id of any of
 * JClaw's threads and signal the whole process, while the program knows only the pid, and JClaw's threads come and go
 * after it is loaded (measured on Linux 7.0 through this program).
 */
public final class MainFenceSignalFilter {

    /** {@code struct seccomp_data}: the syscall number, the audit architecture, then six 64-bit arguments. */
    private static final int NR = 0;
    private static final int ARCH = 4;
    private static final int ARGS = 16;

    private static final short LD_W_ABS = 0x20;
    private static final short JEQ_K = 0x15;
    private static final short RET_K = 0x06;

    private static final int RET_ALLOW = 0x7fff0000;
    private static final int RET_EPERM = 0x00050000 | 1;

    private static final int SIGQUIT = 3;
    private static final int F_SETSIG = 10;
    private static final int TIOCSTI = 0x5412;

    /** x86_64's x32 ABI, whose syscalls the kernel tells apart by this bit under the same audit architecture. */
    private static final int X32 = 0x40000000;

    /** What a syscall is checked for, by which of its arguments names the target and which the signal. */
    private enum Check {
        /** {@code kill(pid, sig)}: the pid, minus the process group, 0 for the caller's group, -1 for all. */
        KILL,
        /** {@code rt_sigqueueinfo(tgid, sig, info)}. */
        PID_THEN_SIGNAL,
        /** {@code tgkill(tgid, tid, sig)} and {@code rt_tgsigqueueinfo(tgid, tid, sig, info)}. */
        PID_THEN_THREAD_THEN_SIGNAL,
        /** {@code tkill(tid, sig)} and {@code pidfd_send_signal(pidfd, sig, info, flags)}: refused whatever the target. */
        UNSEEN_TARGET_THEN_SIGNAL,
        /** {@code fcntl(fd, F_SETSIG, sig)}: the signal the descriptor's owner, any process or group, gets. */
        IO_SIGNAL,
        /** {@code ioctl(fd, TIOCSTI, &c)}, whatever {@code c}: a control character typed in signals the foreground group. */
        TERMINAL_INPUT
    }

    private record Abi(int auditArch, Map<Check, List<Integer>> syscalls) {}

    private static Abi abi(int auditArch, List<Integer> kill, List<Integer> pidThenSignal,
                           List<Integer> pidThenThreadThenSignal, List<Integer> unseenTargetThenSignal,
                           List<Integer> ioSignal, List<Integer> terminalInput) {
        var syscalls = new EnumMap<Check, List<Integer>>(Check.class);
        syscalls.put(Check.KILL, kill);
        syscalls.put(Check.PID_THEN_SIGNAL, pidThenSignal);
        syscalls.put(Check.PID_THEN_THREAD_THEN_SIGNAL, pidThenThreadThenSignal);
        syscalls.put(Check.UNSEEN_TARGET_THEN_SIGNAL, unseenTargetThenSignal);
        syscalls.put(Check.IO_SIGNAL, ioSignal);
        syscalls.put(Check.TERMINAL_INPUT, terminalInput);
        return new Abi(auditArch, syscalls);
    }

    /**
     * The syscall numbers by {@code os.arch}, the native ABI first, then the 32-bit one its kernel also runs: a 64-bit
     * process reaches it too, through {@code int 0x80} on x86_64.
     */
    private static final Map<String, List<Abi>> ABIS = Map.of(
            "amd64", List.of(
                    abi(0xC000003E, List.of(62, X32 | 62), List.of(129, X32 | 524),
                            List.of(234, X32 | 234, 297, X32 | 536), List.of(200, X32 | 200, 424, X32 | 424),
                            List.of(72, X32 | 72), List.of(16, X32 | 514)),
                    abi(0x40000003, List.of(37), List.of(178), List.of(270, 335), List.of(238, 424), List.of(55, 221),
                            List.of(54))),
            "aarch64", List.of(
                    abi(0xC00000B7, List.of(129), List.of(138), List.of(131, 240), List.of(130, 424), List.of(25),
                            List.of(29)),
                    abi(0x40000028, List.of(37), List.of(178), List.of(268, 363), List.of(238, 424), List.of(55, 221),
                            List.of(54))));

    private MainFenceSignalFilter() {}

    /** Where {@link #current} writes and for which architecture, bound only by {@link #callWithSourceForTest}. */
    private record Source(String osArch, Path dir) {}

    private static final ScopedValue<Source> SOURCE_FOR_TEST = ScopedValue.newInstance();

    private static final String FILE_PREFIX = "main-fence-signals-";

    /** A program file and the copies being written beside it, by the pid whose program each holds. */
    private static final Pattern OWN_FILE = Pattern.compile(Pattern.quote(FILE_PREFIX) + "(\\d+)\\.bpf(?:\\..+\\.tmp)?");

    /**
     * This JVM's program, in a file under {@code data/}, which the fence hides, so no fenced command can put another
     * in its place for the next one. The file is named by this JVM's pid, so another JVM started from the same folder,
     * a test JVM or a second JClaw, writes its own, and the one left by a JVM no longer running is removed when this
     * one is written. It is rewritten only when it differs, and through a rename, so a fence starting meanwhile reads
     * the old program or the new one whole.
     *
     * @throws IOException              when the file cannot be read or written, or this process's group read
     * @throws IllegalArgumentException when there is no program for this architecture
     */
    public static Path current() throws IOException {
        var source = SOURCE_FOR_TEST.isBound() ? SOURCE_FOR_TEST.get()
                : new Source(System.getProperty("os.arch", ""), Play.applicationPath.toPath().resolve("data"));
        var abis = abis(source.osArch());
        var pid = ProcessHandle.current().pid();
        var program = compile(abis, pid, processGroup(Files.readString(Path.of("/proc/self/stat"))));
        var file = source.dir().resolve(FILE_PREFIX + pid + ".bpf");
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Arrays.equals(Files.readAllBytes(file), program)) {
            return file;
        }
        Files.createDirectories(source.dir());
        removeLeftovers(source.dir());
        var written = Files.createTempFile(source.dir(), file.getFileName() + ".", ".tmp");
        try {
            Files.write(written, program);
            Files.move(written, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(written);
        }
        return file;
    }

    /** Removes the program files, and copies being written, of every pid no process holds now. */
    private static void removeLeftovers(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            for (var entry : (Iterable<Path>) entries::iterator) {
                var matched = OWN_FILE.matcher(entry.getFileName().toString());
                if (matched.matches() && ProcessHandle.of(Long.parseLong(matched.group(1))).isEmpty()) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    /**
     * Test seam (JF-686): run {@code body} with {@link #current} building the program for {@code osArch} and writing
     * it under {@code dir} in place of {@code data/}, so a test can take the fence's refusal where there is no program
     * or no file. {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T> T callWithSourceForTest(String osArch, Path dir, Supplier<T> body) {
        return ScopedValue.where(SOURCE_FOR_TEST, new Source(osArch, dir)).call(body::get);
    }

    /**
     * The program for a fence around JClaw's process {@code pid}, in process group {@code processGroup}, on
     * {@code osArch}: {@code struct sock_filter} entries in the byte order of both supported architectures.
     *
     * @throws IllegalArgumentException when there is no syscall table for {@code osArch}
     */
    public static byte[] compile(String osArch, long pid, long processGroup) {
        return compile(abis(osArch), pid, processGroup);
    }

    private static List<Abi> abis(String osArch) {
        var abis = ABIS.get(osArch);
        if (abis == null) throw new IllegalArgumentException("no syscall table for the architecture " + osArch);
        return abis;
    }

    private static byte[] compile(List<Abi> abis, long pid, long processGroup) {
        var p = new Program();
        for (int i = 0; i < abis.size(); i++) {
            var abi = abis.get(i);
            var next = "abi" + (i + 1);
            p.load(ARCH);
            p.jumpIfEqual(abi.auditArch(), null, next);
            p.load(NR);
            abi.syscalls().forEach((check, numbers) -> numbers.forEach(nr -> p.jumpIfEqual(nr, check.name(), null)));
            p.ret(RET_ALLOW);
            p.label(next);
        }
        p.ret(RET_ALLOW);

        p.label(Check.KILL.name());
        p.load(arg(1));
        p.jumpIfEqual(SIGQUIT, null, ALLOW);
        p.load(arg(0));
        for (var target : List.of((int) pid, (int) -processGroup, 0, -1)) p.jumpIfEqual(target, DENY, null);
        p.ret(RET_ALLOW);
        targetThenSignal(p, Check.PID_THEN_SIGNAL, 1, pid);
        targetThenSignal(p, Check.PID_THEN_THREAD_THEN_SIGNAL, 2, pid);
        p.label(Check.UNSEEN_TARGET_THEN_SIGNAL.name());
        p.load(arg(1));
        p.jumpIfEqual(SIGQUIT, DENY, ALLOW);
        p.label(Check.IO_SIGNAL.name());
        p.load(arg(1));
        p.jumpIfEqual(F_SETSIG, null, ALLOW);
        p.load(arg(2));
        p.jumpIfEqual(SIGQUIT, DENY, ALLOW);
        p.label(Check.TERMINAL_INPUT.name());
        p.load(arg(1));
        p.jumpIfEqual(TIOCSTI, DENY, ALLOW);
        p.label(DENY);
        p.ret(RET_EPERM);
        p.label(ALLOW);
        p.ret(RET_ALLOW);
        return p.assemble();
    }

    private static void targetThenSignal(Program p, Check check, int signalArg, long pid) {
        p.label(check.name());
        p.load(arg(signalArg));
        p.jumpIfEqual(SIGQUIT, null, ALLOW);
        p.load(arg(0));
        p.jumpIfEqual((int) pid, DENY, ALLOW);
    }

    /** The low half of argument {@code i}, which holds the whole of a pid, a signal or an ioctl request. */
    private static int arg(int i) {
        return ARGS + 8 * i;
    }

    /** The process group in {@code stat}, the text of {@code /proc/<pid>/stat}. */
    public static long processGroup(String stat) {
        // The command name in parentheses may hold spaces and parentheses of its own.
        var fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
        return Long.parseLong(fields[2]);
    }

    private static final String DENY = "deny";
    private static final String ALLOW = "allow";

    /** Classic BPF with forward jumps to named labels, resolved once the whole program is laid out. */
    private static final class Program {
        private record Op(short code, int k, String jumpIfTrue, String jumpIfFalse) {}

        private final List<Op> ops = new ArrayList<>();
        private final Map<String, Integer> labels = new HashMap<>();

        void label(String name) {
            labels.put(name, ops.size());
        }

        void load(int offset) {
            ops.add(new Op(LD_W_ABS, offset, "", ""));
        }

        /** A null target falls through to the next instruction. */
        void jumpIfEqual(int k, @Nullable String jumpIfTrue, @Nullable String jumpIfFalse) {
            ops.add(new Op(JEQ_K, k, jumpIfTrue == null ? "" : jumpIfTrue, jumpIfFalse == null ? "" : jumpIfFalse));
        }

        void ret(int k) {
            ops.add(new Op(RET_K, k, "", ""));
        }

        byte[] assemble() {
            var out = ByteBuffer.allocate(ops.size() * 8).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < ops.size(); i++) {
                var op = ops.get(i);
                out.putShort(op.code());
                out.put(offset(i, op.jumpIfTrue()));
                out.put(offset(i, op.jumpIfFalse()));
                out.putInt(op.k());
            }
            return out.array();
        }

        private byte offset(int from, String label) {
            if (label.isEmpty()) return 0;
            var to = labels.get(label);
            if (to == null) throw new IllegalStateException("no label " + label);
            var distance = to - from - 1;
            if (distance < 0 || distance > 255) throw new IllegalStateException("a jump to " + label + " spans " + distance);
            return (byte) distance;
        }
    }
}
