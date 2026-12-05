import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import tools.HarnessSandbox;
import tools.MainFenceSignalFilter;
import utils.TestJvm;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * JF-686: the seccomp program the Main Agent's fence loads on Linux, run here by a classic BPF evaluator on every
 * host, for both supported architectures and the 32-bit ABI each kernel also runs. {@code SandboxJvmAttachTest} and
 * {@code ShellExecSandboxTest} load it into a real fence on Linux.
 */
class MainFenceSignalFilterTest extends UnitTest {

    private static final long PID = 4242;
    private static final long GROUP = 4100;
    private static final int SIGQUIT = 3;
    private static final int SIGTERM = 15;
    private static final int F_SETOWN = 8;
    private static final int F_SETSIG = 10;
    private static final int TIOCSTI = 0x5412;
    private static final int TCGETS = 0x5401;

    private static final String REFUSED = "EPERM";
    private static final String ALLOWED = "allow";

    private static final int AUDIT_ARCH_X86_64 = 0xC000003E;
    private static final int AUDIT_ARCH_I386 = 0x40000003;
    private static final int AUDIT_ARCH_AARCH64 = 0xC00000B7;
    private static final int AUDIT_ARCH_ARM = 0x40000028;
    private static final int X32 = 0x40000000;

    /** One ABI's numbers for the syscalls the program checks, from the kernel's syscall tables. */
    private record Abi(String osArch, int auditArch, int kill, int tkill, int tgkill, int sigqueueinfo,
                       int tgsigqueueinfo, int pidfdSendSignal, List<Integer> fcntl, int ioctl, int read) {}

    private static final List<Abi> ABIS = List.of(
            new Abi("amd64", AUDIT_ARCH_X86_64, 62, 200, 234, 129, 297, 424, List.of(72), 16, 0),
            new Abi("amd64", AUDIT_ARCH_X86_64, X32 | 62, X32 | 200, X32 | 234, X32 | 524, X32 | 536, X32 | 424,
                    List.of(X32 | 72), X32 | 514, X32),
            new Abi("amd64", AUDIT_ARCH_I386, 37, 238, 270, 178, 335, 424, List.of(55, 221), 54, 3),
            new Abi("aarch64", AUDIT_ARCH_AARCH64, 129, 130, 131, 138, 240, 424, List.of(25), 29, 63),
            new Abi("aarch64", AUDIT_ARCH_ARM, 37, 238, 268, 178, 363, 424, List.of(55, 221), 54, 3));

    /** What the program answers for one syscall: EPERM, allow, or the raw return value of anything else. */
    private static String verdict(byte[] program, int arch, int nr, long... args) {
        var data = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0, nr).putInt(4, arch);
        for (int i = 0; i < args.length; i++) data.putLong(16 + 8 * i, args[i]);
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
                case 0x06 -> {
                    if (k == 0x00050001) return REFUSED;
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
    void theOtherSignallingSyscallsAreRefusedASigquitForJclawsPidAlone() {
        for (var abi : ABIS) {
            var p = program(abi);
            for (var nr : List.of(abi.tkill(), abi.sigqueueinfo())) {
                assertEquals(REFUSED, verdict(p, abi.auditArch(), nr, PID, SIGQUIT), nr + " " + abi);
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, PID + 1, SIGQUIT), nr + " " + abi);
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, PID, SIGTERM), nr + " " + abi);
            }
            for (var nr : List.of(abi.tgkill(), abi.tgsigqueueinfo())) {
                assertEquals(REFUSED, verdict(p, abi.auditArch(), nr, PID, PID, SIGQUIT), nr + " " + abi);
                assertEquals(REFUSED, verdict(p, abi.auditArch(), nr, PID, PID + 7, SIGQUIT), "any of its threads: " + abi);
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, PID + 1, PID, SIGQUIT), nr + " " + abi);
                assertEquals(ALLOWED, verdict(p, abi.auditArch(), nr, PID, PID, SIGTERM), nr + " " + abi);
            }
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
    }

    /**
     * bwrap takes the program only as a descriptor, so a shell opens it and becomes bwrap, named by its path and run
     * with {@code -p}: the model sets the command's environment, and bash as {@code /bin/sh} runs a command hidden in
     * {@code PS4} once {@code SHELLOPTS} turns tracing on, unless {@code -p}.
     */
    @Test
    void aShellThatIgnoresTheModelsShellOptionsOpensTheProgramForBwrap() {
        assertEquals(List.of("/bin/sh", "-p", "-c", "exec \"$@\" 9<\"$0\"", "/srv/jclaw/data/main-fence-signals.bpf",
                        "/usr/bin/bwrap", "--seccomp", "9", "--unshare-user", "--dev-bind", "/", "/", "true"),
                HarnessSandbox.withSignalFilter(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/", "true"),
                        Path.of("/usr/bin/bwrap"), Path.of("/srv/jclaw/data/main-fence-signals.bpf")));
    }

    /** Each test JVM fences its own pid, so each writes a file of its own, and rewrites it only when it differs. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void thisJvmsProgramIsWrittenUnderDataAndRewrittenOnlyWhenItDiffers() throws IOException {
        var expected = MainFenceSignalFilter.compile(System.getProperty("os.arch"), ProcessHandle.current().pid(),
                MainFenceSignalFilter.processGroup(Files.readString(Path.of("/proc/self/stat"))));

        var file = MainFenceSignalFilter.current();

        assertEquals(Play.applicationPath.toPath().resolve("data").resolve("main-fence-signals-test-" + TestJvm.number()
                + ".bpf"), file);
        assertArrayEquals(expected, Files.readAllBytes(file));
        var inode = Files.getAttribute(file, "unix:ino");
        assertEquals(file, MainFenceSignalFilter.current());
        assertEquals(inode, Files.getAttribute(file, "unix:ino"), "the same program is not written again");

        Files.write(file, new byte[] {1, 2, 3});
        assertEquals(file, MainFenceSignalFilter.current());
        assertArrayEquals(expected, Files.readAllBytes(file));
        try (var left = Files.list(file.getParent())) {
            assertEquals(List.of(), left.filter(p -> p.getFileName().toString().startsWith(file.getFileName() + ".")).toList(),
                    "no copy is left behind");
        }
    }

    @Test
    void theProcessGroupIsTheFifthFieldOfStatWhateverTheCommandName() {
        assertEquals(4100, MainFenceSignalFilter.processGroup("4242 (java) S 1 4100 4100 0 -1 4194560 12 0 0 0"));
        assertEquals(99, MainFenceSignalFilter.processGroup("77 (a) b (c) S 1 99 98 0 -1 4194560"),
                "a command name holding a space and parentheses");
    }
}
