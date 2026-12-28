import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import tools.HarnessSandbox;
import tools.MainFenceSignalFilter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * JF-686: the seccomp program the Main Agent's fence loads on Linux, run here by a classic BPF evaluator on every
 * host, for both supported architectures and the 32-bit ABI each kernel also runs. {@code SandboxJvmAttachTest},
 * {@code ShellExecSandboxTest} and {@code FenceFoldersInPlaceTest} load it into a real fence on Linux.
 */
class MainFenceSignalFilterTest extends UnitTest {

    private static final long PID = 4242;
    private static final long GROUP = 4100;
    /** Another of JClaw's thread ids, as HotSpot's VM Thread's would be. */
    private static final long VM_THREAD = PID + 11;
    private static final int SIGQUIT = 3;
    private static final int SIGTERM = 15;
    private static final int F_SETOWN = 8;
    private static final int F_SETSIG = 10;
    private static final int TIOCSTI = 0x5412;
    private static final int TCGETS = 0x5401;

    private static final int CLONE_NEWNS = 0x20000;
    private static final int CLONE_NEWUSER = 0x10000000;
    private static final int CLONE_NEWPID = 0x20000000;
    private static final int CLONE_NEWNET = 0x40000000;
    private static final int UNSHARE_EMPTY_MNTNS = 0x100000;
    /** What glibc starts a thread with, {@code CLONE_PARENT_SETTID} among them, the bit {@code unshare} reads otherwise. */
    private static final int THREAD = 0x3d0f00;

    private static final String REFUSED = "EPERM";
    private static final String UNKNOWN = "ENOSYS";
    private static final String ALLOWED = "allow";

    private static final int AUDIT_ARCH_X86_64 = 0xC000003E;
    private static final int AUDIT_ARCH_I386 = 0x40000003;
    private static final int AUDIT_ARCH_AARCH64 = 0xC00000B7;
    private static final int AUDIT_ARCH_ARM = 0x40000028;
    private static final int X32 = 0x40000000;

    /** One ABI's numbers for the syscalls the program checks, from the kernel's syscall tables. */
    private record Abi(String osArch, int auditArch, int kill, int tkill, int tgkill, int sigqueueinfo,
                       int tgsigqueueinfo, int pidfdSendSignal, List<Integer> fcntl, int ioctl, int read, int cloneCall,
                       int unshare, int setns, int clone3) {}

    private static final List<Abi> ABIS = List.of(
            new Abi("amd64", AUDIT_ARCH_X86_64, 62, 200, 234, 129, 297, 424, List.of(72), 16, 0, 56, 272, 308, 435),
            new Abi("amd64", AUDIT_ARCH_X86_64, X32 | 62, X32 | 200, X32 | 234, X32 | 524, X32 | 536, X32 | 424,
                    List.of(X32 | 72), X32 | 514, X32, X32 | 56, X32 | 272, X32 | 308, X32 | 435),
            new Abi("amd64", AUDIT_ARCH_I386, 37, 238, 270, 178, 335, 424, List.of(55, 221), 54, 3, 120, 310, 346, 435),
            new Abi("aarch64", AUDIT_ARCH_AARCH64, 129, 130, 131, 138, 240, 424, List.of(25), 29, 63, 220, 97, 268, 435),
            new Abi("aarch64", AUDIT_ARCH_ARM, 37, 238, 268, 178, 363, 424, List.of(55, 221), 54, 3, 120, 337, 375, 435));

    /** What the program answers for one syscall: EPERM, ENOSYS, allow, or the raw return value of anything else. */
    private static String verdict(byte[] program, int arch, int nr, long... args) {
        var data = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0, nr).putInt(4, arch);
        IntStream.range(0, args.length).forEach(i -> data.putLong(16 + 8 * i, args[i]));
        var code = ByteBuffer.wrap(program).order(ByteOrder.LITTLE_ENDIAN);
        int accumulator = 0;
        for (int pc = 0; pc < program.length / 8; pc++) {
            short op = code.getShort(pc * 8);
            int jt = code.get(pc * 8 + 2) & 0xff;
            int jf = code.get(pc * 8 + 3) & 0xff;
            int k = code.getInt(pc * 8 + 4);
            switch (op) {
                case 0x20 -> accumulator = data.getInt(k);
                case 0x15 -> pc += accumulator == k ? jt : jf;
                case 0x45 -> pc += (accumulator & k) == 0 ? jf : jt;
                case 0x06 -> {
                    if (k == 0x00050001) return REFUSED;
                    if (k == 0x00050026) return UNKNOWN;
                    if (k == 0x7fff0000) return ALLOWED;
                    return Integer.toHexString(k);
                }
                default -> throw new AssertionError("unexpected opcode 0x%x at %d".formatted(op, pc));
            }
        }
        throw new AssertionError("the program ran off its end");
    }

    private static byte[] program(Abi abi) {
        return MainFenceSignalFilter.compile(abi.osArch(), PID, GROUP);
    }

    @Test
    void aSigquitAimedAtJclawsPidOrAnyGroupItIsInIsRefused() {
        for (var abi : ABIS) {
            var p = program(abi);
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.kill(), PID, SIGQUIT), abi.toString());
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.kill(), -GROUP, SIGQUIT), "its process group: " + abi);
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.kill(), 0, SIGQUIT), "the caller's group: " + abi);
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.kill(), -1, SIGQUIT), "every process: " + abi);
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.kill(), PID | 0x7_0000_0000L, SIGQUIT),
                    "the kernel reads a pid from the low half alone: " + abi);
        }
    }

    @Test
    void anyOtherTargetOrSignalGoesThrough() {
        for (var abi : ABIS) {
            var p = program(abi);
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), PID + 1, SIGQUIT), "another JVM: " + abi);
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), PID - 1, SIGQUIT), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), -(GROUP + 1), SIGQUIT), "another group: " + abi);
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), -PID, SIGQUIT), "no group of that number: " + abi);
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), PID, SIGTERM), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), PID, 0), "whether JClaw is there: " + abi);
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), PID, SIGQUIT - 1), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), PID, SIGQUIT + 1), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.read(), PID, SIGQUIT), "another syscall: " + abi);
        }
    }

    @Test
    void theOtherSignalingSyscallsAreRefusedASigquitForJclawsPidAlone() {
        for (var abi : ABIS) {
            var p = program(abi);
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.sigqueueinfo(), PID, SIGQUIT), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.sigqueueinfo(), PID + 1, SIGQUIT), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.sigqueueinfo(), PID, SIGTERM), abi.toString());
            for (var nr : List.of(abi.tgkill(), abi.tgsigqueueinfo())) {
                assertEquals(REFUSED, verdict(p, abi.auditArch(), nr, PID, PID, SIGQUIT), nr + " " + abi);
                assertEquals(REFUSED, verdict(p, abi.auditArch(), nr, PID, PID + 7, SIGQUIT), "any of its threads: " + abi);
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, PID + 1, PID, SIGQUIT), nr + " " + abi);
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, PID, PID, SIGTERM), nr + " " + abi);
            }
        }
    }

    /**
     * JF-706: a thread id cannot be told apart from another process's, and HotSpot's VM Thread, whose id is not the
     * pid, starts the attach listener on a SIGQUIT of its own, so tkill's SIGQUIT is refused whatever thread it names.
     */
    @Test
    void aSigquitByTkillIsRefusedWhateverThreadItNames() {
        for (var abi : ABIS) {
            var p = program(abi);
            for (var tid : List.of(PID, VM_THREAD, PID + 1, 1L, 0L, -1L, PID | 0x7_0000_0000L)) {
                assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.tkill(), tid, SIGQUIT), tid + " " + abi);
            }
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.tkill(), VM_THREAD, SIGQUIT | 0x7_0000_0000L),
                    "the kernel reads a signal from the low half alone: " + abi);
            for (var signal : List.of(0, SIGQUIT - 1, SIGQUIT + 1, SIGTERM)) {
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.tkill(), VM_THREAD, signal), signal + " " + abi);
            }
        }
    }

    /** JF-706, left open by the operator's ruling: the program knows JClaw's pid and none of its other thread ids. */
    @Test
    void killAndSigqueueinfoToAnotherOfJclawsThreadIdsGoThrough() {
        for (var abi : ABIS) {
            var p = program(abi);
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), VM_THREAD, SIGQUIT), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.sigqueueinfo(), VM_THREAD, SIGQUIT), abi.toString());
        }
    }

    /** A pidfd, an I/O signal's owner and a terminal's foreground group are named where the program cannot see. */
    @Test
    void aSigquitByPidfdAsAnIoSignalOrFromTypedInputIsRefusedWhateverItsTarget() {
        for (var abi : ABIS) {
            var p = program(abi);
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.pidfdSendSignal(), 5, SIGQUIT, 0, 0), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.pidfdSendSignal(), 5, SIGTERM, 0, 0), abi.toString());
            for (var nr : abi.fcntl()) {
                assertEquals(REFUSED, verdict(p, abi.auditArch(), nr, 5, F_SETSIG, SIGQUIT), nr + " " + abi);
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, 5, F_SETSIG, SIGTERM), nr + " " + abi);
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, 5, F_SETOWN, SIGQUIT), nr + " " + abi);
            }
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.ioctl(), 0, TIOCSTI), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.ioctl(), 0, TCGETS), abi.toString());
        }
    }

    /** The fence's program, and the one of a confined run whose folder holds a hidden one (JF-1610). */
    private static List<byte[]> programsKeepingTheMounts(Abi abi) {
        return List.of(program(abi), MainFenceSignalFilter.compileMountNamespaces(abi.osArch()));
    }

    /**
     * JF-1572: the fence's mounts hold only in the namespace bwrap made them in, so no call gives a fenced command another,
     * alone or with other namespaces. {@code setns}'s type 0 takes whatever the descriptor holds.
     */
    @Test
    void aMountNamespaceOfTheCommandsOwnIsRefusedHoweverItAsks() {
        for (var abi : ABIS) for (var p : programsKeepingTheMounts(abi)) {
            for (var flags : List.of(CLONE_NEWNS, CLONE_NEWUSER | CLONE_NEWNS, CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNS)) {
                assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.cloneCall(), flags | 17), flags + " " + abi);
                assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.unshare(), flags), flags + " " + abi);
                assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.setns(), 5, flags), flags + " " + abi);
            }
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.unshare(), CLONE_NEWUSER | UNSHARE_EMPTY_MNTNS), abi.toString());
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.setns(), 5, 0), abi.toString());
            assertEquals(REFUSED, verdict(p, abi.auditArch(), abi.setns(), 5, CLONE_NEWNS | 0x7_0000_0000L),
                    "the kernel reads a type from the low half alone: " + abi);
            assertEquals(UNKNOWN, verdict(p, abi.auditArch(), abi.clone3(), 0x7f00_0000_1000L, 88), abi.toString());
        }
    }

    /** What starts a process or a thread, and the namespaces Chromium's sandbox takes, which leave the mounts as they are. */
    @Test
    void aProcessAThreadAndEveryOtherNamespaceGoThrough() {
        for (var abi : ABIS) for (var p : programsKeepingTheMounts(abi)) {
            var chromium = CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNET;
            for (var flags : List.of(17, THREAD, chromium | 17)) {
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.cloneCall(), flags), flags + " " + abi);
            }
            for (var flags : List.of(0, chromium, CLONE_NEWNS >> 1, CLONE_NEWNS << 1, UNSHARE_EMPTY_MNTNS << 1)) {
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.unshare(), flags), flags + " " + abi);
            }
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.setns(), 5, CLONE_NEWNET), abi.toString());
        }
    }

    /** A confined run has a PID namespace of its own, where JClaw's pid may be that of a JVM the run started itself. */
    @Test
    void aConfinedRunsProgramLeavesEverySignalAlone() {
        for (var abi : ABIS) {
            var p = MainFenceSignalFilter.compileMountNamespaces(abi.osArch());
            for (var target : List.of(PID, -GROUP, 0L, -1L)) {
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.kill(), target, SIGQUIT), target + " " + abi);
            }
            for (var nr : List.of(abi.tkill(), abi.sigqueueinfo(), abi.pidfdSendSignal())) {
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, PID, SIGQUIT), nr + " " + abi);
            }
            for (var nr : List.of(abi.tgkill(), abi.tgsigqueueinfo())) {
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, PID, PID, SIGQUIT), nr + " " + abi);
            }
            for (var nr : abi.fcntl()) {
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, 5, F_SETSIG, SIGQUIT), nr + " " + abi);
            }
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.ioctl(), 0, TIOCSTI), abi.toString());
            assertEquals(ALLOWED, verdict(p, abi.auditArch(), abi.read(), 5, CLONE_NEWNS), "another syscall: " + abi);
        }
    }

    /** Each ABI is checked by its own numbers: x86_64's kill, 62, is ustat on i386, and i386's, 37, is x86_64's alarm. */
    @Test
    void aNumberIsReadUnderItsOwnArchitectureOnly() {
        var amd64 = MainFenceSignalFilter.compile("amd64", PID, GROUP);
        assertEquals(ALLOWED, verdict(amd64, AUDIT_ARCH_I386, 62, PID, SIGQUIT));
        assertEquals(ALLOWED, verdict(amd64, AUDIT_ARCH_X86_64, 37, PID, SIGQUIT));
        assertEquals(ALLOWED, verdict(amd64, AUDIT_ARCH_AARCH64, 129, PID, SIGQUIT), "an architecture this kernel never runs");
        var aarch64 = MainFenceSignalFilter.compile("aarch64", PID, GROUP);
        assertEquals(ALLOWED, verdict(aarch64, AUDIT_ARCH_AARCH64, 62, PID, SIGQUIT));
        assertEquals(ALLOWED, verdict(aarch64, AUDIT_ARCH_ARM, 129, PID, SIGQUIT));
        assertEquals(ALLOWED, verdict(aarch64, AUDIT_ARCH_X86_64, 62, PID, SIGQUIT));
    }

    @Test
    void anArchitectureWithNoTableHasNoProgram() {
        var thrown = assertThrows(IllegalArgumentException.class,
                () -> MainFenceSignalFilter.compile("riscv64", PID, GROUP));
        assertEquals("no syscall table for the architecture riscv64", thrown.getMessage());
        thrown = assertThrows(IllegalArgumentException.class, () -> MainFenceSignalFilter.compileMountNamespaces("riscv64"));
        assertEquals("no syscall table for the architecture riscv64", thrown.getMessage());
    }

    /**
     * bwrap takes the program only as a descriptor, so a shell opens it and becomes bwrap, named by its path. The shell
     * gets no option: busybox ash, {@code /bin/sh} on Alpine, refuses {@code -p} and exits 2.
     */
    @Test
    void aShellWithNoOptionOpensTheProgramForBwrapByItsPath() {
        assertEquals(List.of("/bin/sh", "-c", "exec \"$@\" 9<\"$0\"", "/srv/jclaw/data/main-fence-signals-4242.bpf",
                        "/usr/bin/bwrap", "--seccomp", "9", "--unshare-user", "--dev-bind", "/", "/", "true"),
                HarnessSandbox.withSignalFilter(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/", "true"),
                        Path.of("/usr/bin/bwrap"), Path.of("/srv/jclaw/data/main-fence-signals-4242.bpf")));
    }

    /**
     * JF-686: the shell and a bwrap that is not setuid run outside the sandbox, so the model's loader variables and a
     * shell's start variables never reach them: they get JClaw's own, and env, the command's first step inside, sets
     * every one the command holds, a value it shares with JClaw's included, since a setuid bwrap's loader drops that,
     * and unsets JClaw's others. Every other variable, a credential's included, stays out of the argv.
     */
    @Test
    void theModelsStartVariablesAreSetInsideAndNeverReachTheProcessesOutsideIt() {
        var env = new LinkedHashMap<String, String>();
        env.put("PATH", "/usr/bin");
        env.put("LD_PRELOAD", "/w/evil.so");
        env.put("GCONV_PATH", "/w/gconv");
        env.put("TMPDIR", "/tmp");
        env.put("SHELLOPTS", "xtrace");
        env.put("PS4", "$(touch /w/ran)");
        env.put("BASH_FUNC_exec%%", "() { :; }");
        env.put("MCP_TOKEN", "s3cr3t");
        var jclaw = Map.of("PATH", "/bin", "TMPDIR", "/tmp", "LD_LIBRARY_PATH", "/opt/lib", "ENV", "/etc/jclaw.rc",
                "HOME", "/home/op");

        var start = HarnessSandbox.withStartVariablesInside(List.of("/bin/sh", "-c", "echo hi"), env, jclaw);

        assertEquals(List.of("/usr/bin/env", "-u", "ENV", "-u", "LD_LIBRARY_PATH", "--", "BASH_FUNC_exec%%=() { :; }",
                "GCONV_PATH=/w/gconv", "LD_PRELOAD=/w/evil.so", "PS4=$(touch /w/ran)", "SHELLOPTS=xtrace", "TMPDIR=/tmp",
                "/bin/sh", "-c", "echo hi"), start.argv());
        assertEquals(Map.of("PATH", "/usr/bin", "MCP_TOKEN", "s3cr3t", "TMPDIR", "/tmp", "LD_LIBRARY_PATH", "/opt/lib",
                "ENV", "/etc/jclaw.rc"), start.environment());
    }

    /** Each name bash's {@code -p} ignored, set inside where the model gives one, so no shell outside reads it. */
    @Test
    void everyShellStartVariableIsSetInside() {
        var env = Stream.of("BASHOPTS", "BASH_ENV", "CDPATH", "ENV", "GLOBIGNORE", "PS4", "SHELLOPTS", "BASH_FUNC_f%%")
                .collect(Collectors.toMap(Function.identity(), _ -> "v", (_, last) -> last, LinkedHashMap::new));
        env.put("BASH_FUNC", "not a function");
        env.put("PS1", "not read by sh -c");

        var start = HarnessSandbox.withStartVariablesInside(List.of("true"), env, Map.of());

        assertEquals(List.of("/usr/bin/env", "--", "BASHOPTS=v", "BASH_ENV=v", "BASH_FUNC_f%%=v", "CDPATH=v", "ENV=v",
                "GLOBIGNORE=v", "PS4=v", "SHELLOPTS=v", "true"), start.argv());
        assertEquals(Map.of("BASH_FUNC", "not a function", "PS1", "not read by sh -c"), start.environment());
    }

    /** A start variable only JClaw holds is unset inside, with nothing set, and the command still starts after env. */
    @Test
    void aStartVariableOnlyJclawHoldsIsUnsetInside() {
        var start = HarnessSandbox.withStartVariablesInside(List.of("true"), Map.of("PATH", "/usr/bin"),
                Map.of("LD_LIBRARY_PATH", "/opt/lib"));
        assertEquals(List.of("/usr/bin/env", "-u", "LD_LIBRARY_PATH", "--", "true"), start.argv());
        assertEquals(Map.of("PATH", "/usr/bin", "LD_LIBRARY_PATH", "/opt/lib"), start.environment());
    }

    @Test
    void aCommandWithNoStartVariableStartsAsItIs() {
        var start = HarnessSandbox.withStartVariablesInside(List.of("/bin/sh", "-c", "echo hi"),
                Map.of("PATH", "/usr/bin", "MCP_TOKEN", "s3cr3t"), Map.of("PATH", "/bin", "HOME", "/home/op"));
        assertEquals(List.of("/bin/sh", "-c", "echo hi"), start.argv());
        assertEquals(Map.of("PATH", "/usr/bin", "MCP_TOKEN", "s3cr3t"), start.environment());
        var empty = HarnessSandbox.withStartVariablesInside(List.of("true"), Map.of(), Map.of());
        assertEquals(new HarnessSandbox.FencedStart(List.of("true"), Map.of()), empty);
    }

    /** bwrap cannot load a seccomp program everywhere, so the fence probes it the way it starts. */
    @Test
    void theFiltersProbeIsTheFencesProbeLoadingTheProgram() {
        assertEquals(List.of("/bin/sh", "-c", "exec \"$@\" 9<\"$0\"", "/f.bpf", "/usr/bin/bwrap", "--seccomp", "9",
                        "--unshare-user", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc", "--tmpfs", "/tmp", "true"),
                HarnessSandbox.mainFenceFilterProbe(false, Path.of("/usr/bin/bwrap"), Path.of("/f.bpf")));
        assertEquals(List.of("/bin/sh", "-c", "exec \"$@\" 9<\"$0\"", "/f.bpf", "/usr/bin/bwrap", "--seccomp", "9",
                        "--unshare-user", "--cap-drop", "ALL", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                        "--tmpfs", "/tmp", "true"),
                HarnessSandbox.mainFenceFilterProbe(true, Path.of("/usr/bin/bwrap"), Path.of("/f.bpf")));
    }

    /** The first executable file of that name on JClaw's PATH, which a ProcessBuilder would start. */
    @Test
    void bwrapIsFoundOnJclawsPathAsAProcessBuilderFindsIt() throws IOException {
        var root = Files.createTempDirectory("jf686-path-");
        try {
            var empty = Files.createDirectory(root.resolve("empty"));
            var notExecutable = Files.createDirectory(root.resolve("plain"));
            Files.writeString(notExecutable.resolve("bwrap"), "");
            var aFolder = Files.createDirectories(root.resolve("folder").resolve("bwrap"));
            var found = Files.createDirectory(root.resolve("bin"));
            Files.writeString(found.resolve("bwrap"), "");
            Files.setPosixFilePermissions(found.resolve("bwrap"), PosixFilePermissions.fromString("rwxr-xr-x"));
            var later = Files.createDirectory(root.resolve("later"));
            Files.writeString(later.resolve("bwrap"), "");
            Files.setPosixFilePermissions(later.resolve("bwrap"), PosixFilePermissions.fromString("rwxr-xr-x"));

            assertEquals(found.resolve("bwrap"), HarnessSandbox.onJclawPath("bwrap",
                    String.join(":", "", empty.toString(), notExecutable.toString(), aFolder.getParent().toString(),
                            found.toString(), later.toString())));
            assertEquals(later.resolve("bwrap"), HarnessSandbox.onJclawPath("bwrap", later.toString()));
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void aBwrapMissingFromJclawsPathStartsNoFence() throws IOException {
        var empty = Files.createTempDirectory("jf686-path-");
        try {
            for (var path : Arrays.asList(empty.toString(), "", null)) {
                var thrown = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                        () -> HarnessSandbox.onJclawPath("bwrap", path));
                assertEquals("'bwrap' is not on JClaw's PATH", thrown.getMessage(), Objects.toString(path));
            }
        } finally {
            Files.delete(empty);
        }
    }

    /** Checked before anything is read or written, so on any host. */
    @Test
    void anArchitectureWithNoTableWritesNoProgram() throws IOException {
        var dir = Files.createTempDirectory("jf686-filter-");
        try {
            var thrown = MainFenceSignalFilter.callWithSourceForTest("riscv64", dir,
                    () -> assertThrows(IllegalArgumentException.class, MainFenceSignalFilter::current));
            assertEquals("no syscall table for the architecture riscv64", thrown.getMessage());
            try (var left = Files.list(dir)) {
                assertEquals(List.of(), left.toList());
            }
        } finally {
            Files.delete(dir);
        }
    }

    /**
     * The file is named by the JVM's pid, so another JVM from the same folder never writes this one's, and is
     * rewritten only when it differs. A file or copy a JVM no longer running left is removed; a live one's is kept.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void thisJvmsProgramIsWrittenUnderItsPidAndALeftoverOfAnEndedJvmIsRemoved() throws Exception {
        var pid = ProcessHandle.current().pid();
        var expected = MainFenceSignalFilter.compile(System.getProperty("os.arch"), pid,
                MainFenceSignalFilter.processGroup(Files.readString(Path.of("/proc/self/stat"))));
        var dir = Files.createTempDirectory("jf686-filter-");
        var ended = new ProcessBuilder("/bin/true").start();
        ended.waitFor();
        var running = new ProcessBuilder("/bin/sleep", "60").start();
        try {
            var endedFile = Files.writeString(dir.resolve("main-fence-signals-" + ended.pid() + ".bpf"), "old");
            var endedCopy = Files.writeString(dir.resolve("main-fence-signals-" + ended.pid() + ".bpf.123.tmp"), "old");
            var runningFile = Files.writeString(dir.resolve("main-fence-signals-" + running.pid() + ".bpf"), "other");
            var unrelated = Files.writeString(dir.resolve("main-fence-signals-x.bpf"), "kept");

            var file = MainFenceSignalFilter.callWithSourceForTest(System.getProperty("os.arch"), dir,
                    () -> current());

            assertEquals(dir.resolve("main-fence-signals-" + pid + ".bpf"), file);
            assertArrayEquals(expected, Files.readAllBytes(file));
            assertFalse(Files.exists(endedFile));
            assertFalse(Files.exists(endedCopy));
            assertEquals("other", Files.readString(runningFile));
            assertEquals("kept", Files.readString(unrelated));
            var inode = Files.getAttribute(file, "unix:ino");
            assertEquals(file, MainFenceSignalFilter.callWithSourceForTest(System.getProperty("os.arch"), dir, () -> current()));
            assertEquals(inode, Files.getAttribute(file, "unix:ino"), "the same program is not written again");

            Files.write(file, new byte[] {1, 2, 3});
            assertEquals(file, MainFenceSignalFilter.callWithSourceForTest(System.getProperty("os.arch"), dir, () -> current()));
            assertArrayEquals(expected, Files.readAllBytes(file));
            try (var left = Files.list(dir)) {
                assertEquals(Set.of(file, runningFile, unrelated), left.collect(Collectors.toUnmodifiableSet()),
                        "no copy is left behind");
            }
        } finally {
            running.destroyForcibly().waitFor();
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /** Production's source: data/ under the application, which the fence hides. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void outsideATestBindingTheProgramIsUnderData() throws IOException {
        assertEquals(Play.applicationPath.toPath().resolve("data").resolve("main-fence-signals-"
                + ProcessHandle.current().pid() + ".bpf"), MainFenceSignalFilter.current());
    }

    private static Path current() {
        try {
            return MainFenceSignalFilter.current();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void theProcessGroupIsTheFifthFieldOfStatWhateverTheCommandName() {
        assertEquals(4100, MainFenceSignalFilter.processGroup("4242 (java) S 1 4100 4100 0 -1 4194560 12 0 0 0"));
        assertEquals(99, MainFenceSignalFilter.processGroup("77 (a) b (c) S 1 99 98 0 -1 4194560"),
                "a command name holding a space and parentheses");
    }
}
