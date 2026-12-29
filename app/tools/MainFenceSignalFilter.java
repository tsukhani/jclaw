package tools;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * The seccomp program bwrap loads into the Main Agent's fence on Linux (JF-686), as the classic BPF its
 * {@code --seccomp} reads. Once the socket the fence covers is removed, a SIGQUIT has HotSpot bind a new one, so the
 * program refuses with EPERM a SIGQUIT to JClaw's pid, its process group, the caller's group (JClaw's: nothing starts
 * the fence in a session of its own) or every process. A SIGQUIT to any other process by {@code kill}, {@code tgkill},
 * {@code rt_sigqueueinfo} or {@code rt_tgsigqueueinfo} goes through this program, jcmd's {@code kill} at another JVM
 * among them; {@link MainFenceLandlock} refuses it where the kernel can. Where the program cannot tell JClaw's target
 * from another's, a SIGQUIT is refused whoever it targets: {@code tkill} names a thread, and HotSpot's VM Thread, whose
 * id is not the pid, starts the listener on one (JF-706); a pidfd or a descriptor's I/O signal names it where the
 * program cannot see. So musl's {@code raise()} and {@code pthread_kill()}, which call {@code tkill}, fail with EPERM
 * for a SIGQUIT a fenced program sends itself (inferred from musl's source). Every {@code TIOCSTI} is refused, whatever
 * it types: the character, which a terminal turns into a SIGQUIT for its foreground group, sits behind a pointer the
 * program cannot read.
 *
 * <p>{@code kill} and {@code rt_sigqueueinfo} take the id of any of JClaw's threads and signal the whole process,
 * while the program knows only the pid, and JClaw's threads come and go after it is loaded (measured on Linux 7.0
 * through this program, JF-706). Landlock's signal scope refuses both where the kernel has it
 * ({@link MainFenceLandlock}); on a kernel without it they stay open, by the operator's ruling.
 *
 * <p>The program also keeps a fenced command among the fence's mounts (JF-1572). What the fence hides or keeps in place
 * it mounts something over, which holds only in the mount namespace bwrap made: from one of its own, which any user may
 * have inside a user namespace, a command could leave those mounts behind. {@code clone}, {@code unshare},
 * {@code setns} and {@code clone3} are the only calls that give a process another, so each is refused one, while every
 * other kind of namespace goes through: Chromium's sandbox takes a user, a PID and a network namespace.
 *
 * <p>That last part is a program of its own too, {@link #mountNamespacesOnly}, for a confined run (JF-1610).
 */
public final class MainFenceSignalFilter {

    /** {@code struct seccomp_data}: the syscall number, the audit architecture, then six 64-bit arguments. */
    private static final int NR = 0;
    private static final int ARCH = 4;
    private static final int ARGS = 16;

    private static final short LD_W_ABS = 0x20;
    private static final short JEQ_K = 0x15;
    private static final short JSET_K = 0x45;
    private static final short RET_K = 0x06;

    private static final int RET_ALLOW = 0x7fff0000;
    private static final int RET_EPERM = 0x00050000 | 1;
    private static final int RET_ENOSYS = 0x00050000 | 38;

    private static final int SIGQUIT = 3;
    private static final int F_SETSIG = 10;
    private static final int TIOCSTI = 0x5412;
    private static final int CLONE_NEWNS = 0x00020000;
    /** An {@code unshare} flag that asks for a mount namespace without {@link #CLONE_NEWNS}; for {@code clone}, the bit every thread is started with. */
    private static final int UNSHARE_EMPTY_MNTNS = 0x00100000;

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
        TERMINAL_INPUT,
        /** {@code clone(flags, …)}. */
        CLONE,
        /** {@code unshare(flags)}. */
        UNSHARE,
        /** {@code setns(fd, type)}: a mount namespace, or with type 0 whatever the descriptor holds, which the program cannot see. */
        SETNS,
        /** {@code clone3(args, size)}, its flags behind a pointer: refused as by a kernel without it, so a C library calls {@code clone}. */
        CLONE3;

        /** What {@link #mountNamespaces} answers. */
        private static final Set<Check> OF_MOUNT_NAMESPACES = Collections.unmodifiableSet(EnumSet.of(CLONE, UNSHARE, SETNS, CLONE3));
        private static final Set<Check> ALL = Collections.unmodifiableSet(EnumSet.allOf(Check.class));
    }

    private record Abi(int auditArch, Map<Check, List<Integer>> syscalls) {}

    /** The checks in their own order, so every JVM compiles the same program. */
    private static Abi abi(int auditArch, Map<Check, List<Integer>> syscalls) {
        return new Abi(auditArch, new EnumMap<>(syscalls));
    }

    /**
     * The syscall numbers by {@code os.arch}, the native ABI first, then the 32-bit one its kernel also runs: a 64-bit
     * process reaches it too, through {@code int 0x80} on x86_64.
     */
    private static final Map<String, List<Abi>> ABIS = Map.of(
            "amd64", List.of(
                    abi(0xC000003E, Map.of(
                            Check.KILL, List.of(62, X32 | 62),
                            Check.PID_THEN_SIGNAL, List.of(129, X32 | 524),
                            Check.PID_THEN_THREAD_THEN_SIGNAL, List.of(234, X32 | 234, 297, X32 | 536),
                            Check.UNSEEN_TARGET_THEN_SIGNAL, List.of(200, X32 | 200, 424, X32 | 424),
                            Check.IO_SIGNAL, List.of(72, X32 | 72),
                            Check.TERMINAL_INPUT, List.of(16, X32 | 514),
                            Check.CLONE, List.of(56, X32 | 56),
                            Check.UNSHARE, List.of(272, X32 | 272),
                            Check.SETNS, List.of(308, X32 | 308),
                            Check.CLONE3, List.of(435, X32 | 435))),
                    abi(0x40000003, Map.of(
                            Check.KILL, List.of(37),
                            Check.PID_THEN_SIGNAL, List.of(178),
                            Check.PID_THEN_THREAD_THEN_SIGNAL, List.of(270, 335),
                            Check.UNSEEN_TARGET_THEN_SIGNAL, List.of(238, 424),
                            Check.IO_SIGNAL, List.of(55, 221),
                            Check.TERMINAL_INPUT, List.of(54),
                            Check.CLONE, List.of(120),
                            Check.UNSHARE, List.of(310),
                            Check.SETNS, List.of(346),
                            Check.CLONE3, List.of(435)))),
            "aarch64", List.of(
                    abi(0xC00000B7, Map.of(
                            Check.KILL, List.of(129),
                            Check.PID_THEN_SIGNAL, List.of(138),
                            Check.PID_THEN_THREAD_THEN_SIGNAL, List.of(131, 240),
                            Check.UNSEEN_TARGET_THEN_SIGNAL, List.of(130, 424),
                            Check.IO_SIGNAL, List.of(25),
                            Check.TERMINAL_INPUT, List.of(29),
                            Check.CLONE, List.of(220),
                            Check.UNSHARE, List.of(97),
                            Check.SETNS, List.of(268),
                            Check.CLONE3, List.of(435))),
                    abi(0x40000028, Map.of(
                            Check.KILL, List.of(37),
                            Check.PID_THEN_SIGNAL, List.of(178),
                            Check.PID_THEN_THREAD_THEN_SIGNAL, List.of(268, 363),
                            Check.UNSEEN_TARGET_THEN_SIGNAL, List.of(238, 424),
                            Check.IO_SIGNAL, List.of(55, 221),
                            Check.TERMINAL_INPUT, List.of(54),
                            Check.CLONE, List.of(120),
                            Check.UNSHARE, List.of(337),
                            Check.SETNS, List.of(375),
                            Check.CLONE3, List.of(435)))));

    private MainFenceSignalFilter() {}

    /** Where a program is written and for which architecture, bound only by {@link #callWithSourceForTest}. */
    private record Source(String osArch, Path dir) {
        static Source inUse() {
            return SOURCE_FOR_TEST.isBound() ? SOURCE_FOR_TEST.get()
                    : new Source(System.getProperty("os.arch", ""), MainFenceFiles.folder());
        }
    }

    private static final ScopedValue<Source> SOURCE_FOR_TEST = ScopedValue.newInstance();

    /**
     * This JVM's program, in a file under {@code data/} ({@link MainFenceFiles#keep}).
     *
     * @throws IOException              when the file cannot be read or written, or this process's group read
     * @throws IllegalArgumentException when there is no program for this architecture
     */
    public static Path current() throws IOException {
        var source = Source.inUse();
        var abis = abis(source.osArch());
        var pid = ProcessHandle.current().pid();
        var program = compile(abis, pid, processGroup(Files.readString(Path.of("/proc/self/stat"))));
        return MainFenceFiles.keep(source.dir(), "main-fence-signals-", ".bpf", program);
    }

    /**
     * The program that refuses a mount namespace and nothing else, in a file as {@link #current}'s. A confined run has a PID
     * namespace of its own, so it signals no process of JClaw's, and there JClaw's pid may be that of the run's own JVM.
     *
     * @throws IOException              when the file cannot be read or written
     * @throws IllegalArgumentException when there is no program for this architecture
     */
    public static Path mountNamespacesOnly() throws IOException {
        var source = Source.inUse();
        return MainFenceFiles.keep(source.dir(), "confined-run-mounts-", ".bpf", compileMountNamespaces(source.osArch()));
    }

    /**
     * Test seam (JF-686): run {@code body} with {@link #current} and {@link #mountNamespacesOnly} building their program for
     * {@code osArch} and writing it under {@code dir} in place of {@code data/}, so a test can take the refusal where there is
     * no program or no file. {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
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

    /**
     * The program of {@link #mountNamespacesOnly} for {@code osArch}, as {@link #compile(String, long, long)} gives it.
     *
     * @throws IllegalArgumentException when there is no syscall table for {@code osArch}
     */
    public static byte[] compileMountNamespaces(String osArch) {
        return compile(abis(osArch), Check.OF_MOUNT_NAMESPACES, _ -> {});
    }

    private static List<Abi> abis(String osArch) {
        var abis = ABIS.get(osArch);
        if (abis == null) throw new IllegalArgumentException("no syscall table for the architecture " + osArch);
        return abis;
    }

    private static byte[] compile(List<Abi> abis, long pid, long processGroup) {
        return compile(abis, Check.ALL, p -> signals(p, pid, processGroup));
    }

    /** The program for {@code checks}, of which {@code others} answers all but {@link Check#OF_MOUNT_NAMESPACES}. */
    private static byte[] compile(List<Abi> abis, Set<Check> checks, Consumer<Program> others) {
        var p = new Program();
        IntStream.range(0, abis.size()).forEach(i -> {
            var abi = abis.get(i);
            var next = "abi" + (i + 1);
            p.load(ARCH);
            p.jumpIfEqual(abi.auditArch(), null, next);
            p.load(NR);
            abi.syscalls().forEach((check, numbers) -> {
                if (checks.contains(check)) numbers.forEach(nr -> p.jumpIfEqual(nr, check.name(), null));
            });
            p.ret(RET_ALLOW);
            p.label(next);
        });
        p.ret(RET_ALLOW);
        others.accept(p);
        mountNamespaces(p);
        p.label(DENY);
        p.ret(RET_EPERM);
        p.label(ALLOW);
        p.ret(RET_ALLOW);
        return p.assemble();
    }

    private static void signals(Program p, long pid, long processGroup) {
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
    }

    private static void mountNamespaces(Program p) {
        p.label(Check.CLONE.name());
        p.load(arg(0));
        p.jumpIfAnyBit(CLONE_NEWNS, DENY, ALLOW);
        p.label(Check.UNSHARE.name());
        p.load(arg(0));
        p.jumpIfAnyBit(CLONE_NEWNS | UNSHARE_EMPTY_MNTNS, DENY, ALLOW);
        p.label(Check.SETNS.name());
        p.load(arg(1));
        p.jumpIfEqual(0, DENY, null);
        p.jumpIfAnyBit(CLONE_NEWNS, DENY, ALLOW);
        p.label(Check.CLONE3.name());
        p.ret(RET_ENOSYS);
    }

    private static void targetThenSignal(Program p, Check check, int signalArg, long pid) {
        p.label(check.name());
        p.load(arg(signalArg));
        p.jumpIfEqual(SIGQUIT, null, ALLOW);
        p.load(arg(0));
        p.jumpIfEqual((int) pid, DENY, ALLOW);
    }

    /** The low half of argument {@code i}, which holds the whole of a pid, a signal, an ioctl request or a namespace flag. */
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

        /** Whether what was loaded has any bit of {@code k} set. */
        void jumpIfAnyBit(int k, String jumpIfTrue, String jumpIfFalse) {
            ops.add(new Op(JSET_K, k, jumpIfTrue, jumpIfFalse));
        }

        void ret(int k) {
            ops.add(new Op(RET_K, k, "", ""));
        }

        byte[] assemble() {
            var out = ByteBuffer.allocate(ops.size() * 8).order(ByteOrder.LITTLE_ENDIAN);
            IntStream.range(0, ops.size()).forEach(i -> {
                var op = ops.get(i);
                out.putShort(op.code());
                out.put(offset(i, op.jumpIfTrue()));
                out.put(offset(i, op.jumpIfFalse()));
                out.putInt(op.k());
            });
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
