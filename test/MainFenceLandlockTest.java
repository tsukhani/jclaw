import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.security.auth.module.UnixSystem;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import services.OwnAttachListener;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import tools.LockedMountCheck;
import tools.MainFenceLandlock;
import tools.MainFenceLandlock.Helper;
import tools.MainFenceLandlock.Scope;
import tools.MainFenceLandlockLauncher;
import tools.ShellExecTool;
import utils.SubprocessEnv;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-793: the step that applies Landlock's scopes in the Main Agent's Linux fence. What it puts ahead of a command, and
 * what each answer of its probe leads to, run on every host; on Linux both helpers, Perl and JClaw's Java, run on the
 * real kernel. What the scopes keep a fenced command from is in {@code SandboxSameUserServiceTest},
 * {@code SandboxSignalTest} and {@code SandboxJvmAttachTest}.
 */
class MainFenceLandlockTest extends TransactionalUnitTest {

    private static final Scope ABSTRACT = new Scope("LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET", 1,
            "connect to an abstract socket outside the fence");
    private static final Scope SIGNAL = new Scope("LANDLOCK_SCOPE_SIGNAL", 2, "signal a process outside it");
    /** A bit no kernel knows, so a real one answers it as RHEL 9.7's answers the signal scope. */
    private static final Scope UNKNOWN = new Scope("LANDLOCK_SCOPE_OF_A_LATER_KERNEL", 1L << 40, "do something new");

    private static final int CREATE_RULESET = 444;
    private static final int RESTRICT_SELF = 446;
    private static final int EPERM = 1;
    private static final int ENOSYS = 38;

    // Classic BPF's codes, the offsets in struct seccomp_data and the answers, from linux/bpf_common.h and linux/seccomp.h.
    private static final int LOAD = 0x20;
    private static final int SKIP_UNLESS = 0x15;
    private static final int RETURN = 0x06;
    private static final int SYSCALL = 0;
    private static final int THIRD_ARGUMENT = 32;
    private static final int ERRNO = 0x00050000;
    private static final int ALLOW = 0x7fff0000;

    private static final boolean ROOT = OS.LINUX.isCurrentOs()
            && new UnixSystem().getUid() == 0;
    private static final List<String> SANDBOX = HarnessSandbox.mainFenceLandlockProbe(ROOT);

    private final List<Process> started = new ArrayList<>();
    private Path scratch;

    @BeforeEach
    void setUp() throws IOException {
        ShellSandboxDefaults.reset();
        MainFenceLandlock.forgetKernelForTest();
        scratch = Files.createTempDirectory("jf793-");
    }

    @AfterEach
    void tearDown() throws IOException {
        started.forEach(Process::destroyForcibly);
        ShellSandboxDefaults.reset();
        MainFenceLandlock.forgetKernelForTest();
        try (var walk = Files.walk(scratch)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    // ===== What goes ahead of the command =====

    @Test
    void theStepIsFirstAndItsHelpersVariablesReachTheCommandOnlyFromInside() {
        var perl = step(Helper.PERL, "missing= why=");
        var inside = HarnessSandbox.withStartVariablesInside(List.of("/bin/sh", "-c", "true"),
                Map.of("A", "1", "PERL5LIB", "/evil", "PERL5OPT", "-MEvil", "PERL5DB", "evil()", "LD_PRELOAD", "/evil.so"),
                Map.of("A", "1", "PERL5LIB", "/ours", "PERL_BADLANG", "1", "LD_PRELOAD", "/ours.so"), perl);

        assertEquals(concat(perl.argv(), List.of("/usr/bin/env", "--", "LD_PRELOAD=/evil.so", "PERL5DB=evil()",
                "PERL5LIB=/evil", "PERL5OPT=-MEvil", "/bin/sh", "-c", "true")), inside.argv());
        assertEquals(Map.of("A", "1", "LD_PRELOAD", "/ours.so", "PERL_BADLANG", "0"), inside.environment(),
                "the step gets none of Perl's variables, JClaw's own included");
    }

    @Test
    void theJavaStepStartsWithNoneOfTheVariablesTheJdkTakesOptionsFrom() {
        var jar = Path.of("/data/step.jar");
        var java = new MainFenceLandlock.Step(MainFenceLandlock.stepArgv(Helper.JDK, List.of(jar), "run",
                MainFenceLandlock.SCOPES), Helper.JDK, List.of(jar));
        var inside = HarnessSandbox.withStartVariablesInside(List.of("java"),
                Map.of("PERL5OPT", "-w", "JAVA_TOOL_OPTIONS", "-javaagent:evil.jar", "_JAVA_OPTIONS", "-Da=1"),
                Map.of("JAVA_TOOL_OPTIONS", "-XX:+UseZGC", "JDK_JAVA_OPTIONS", "-Db=2"), java);

        assertEquals(concat(java.argv(), List.of("/usr/bin/env", "--", "JAVA_TOOL_OPTIONS=-javaagent:evil.jar",
                "_JAVA_OPTIONS=-Da=1", "java")), inside.argv());
        assertEquals(Map.of("PERL5OPT", "-w"), inside.environment());
    }

    @Test
    void aCommandWithNoneOfThoseVariablesStartsRightAfterTheStepAndWithoutAStepAsBefore() {
        var perl = step(Helper.PERL, "missing= why=");
        var environment = Map.of("A", "1");

        var behind = HarnessSandbox.withStartVariablesInside(List.of("true"), environment, Map.of(), perl);
        assertEquals(concat(perl.argv(), List.of("true")), behind.argv());
        assertEquals(Map.of("A", "1", "PERL_BADLANG", "0"), behind.environment());

        var none = HarnessSandbox.withStartVariablesInside(List.of("true"), environment, Map.of(), null);
        assertEquals(new HarnessSandbox.FencedStart(List.of("true"), environment), none);
    }

    /** JClaw's own values are left out as well: a module its {@code PERL5OPT} names would run ahead of the scopes too. */
    @Test
    void theProbeStartsWithNoneOfTheVariablesItsHelperReads() {
        var jclaw = Map.of("PATH", "/bin", "PERL5OPT", "-MOurs", "PERL5LIB", "/ours", "JDK_JAVA_OPTIONS", "-Da=1",
                "_JAVA_OPTIONS", "-Db=2");
        var jar = List.of(Path.of("/data/step.jar"));

        assertEquals(concat(List.of("/usr/bin/env", "-u", "PERL5LIB", "-u", "PERL5OPT", "PERL_BADLANG=0"), SANDBOX,
                        MainFenceLandlock.stepArgv(Helper.PERL, List.of(), "probe", MainFenceLandlock.SCOPES)),
                MainFenceLandlock.probeArgv(SANDBOX, Helper.PERL, List.of(), MainFenceLandlock.SCOPES, jclaw));
        assertEquals(concat(List.of("/usr/bin/env", "-u", "JDK_JAVA_OPTIONS", "-u", "_JAVA_OPTIONS"), SANDBOX,
                        MainFenceLandlock.stepArgv(Helper.JDK, jar, "probe", MainFenceLandlock.SCOPES)),
                MainFenceLandlock.probeArgv(SANDBOX, Helper.JDK, jar, MainFenceLandlock.SCOPES, jclaw));
    }

    @Test
    void aHostWithoutAPerlItCanRunGetsTheJavaStep() throws IOException {
        var perl = Files.createFile(scratch.resolve("perl"));

        assertEquals(Helper.JDK, MainFenceLandlock.hostHelper(scratch.resolve("none")));
        assertEquals(Helper.JDK, MainFenceLandlock.hostHelper(perl), "a file that is no program");
        assertEquals(Helper.JDK, MainFenceLandlock.hostHelper(scratch), "a folder");
        assertTrue(perl.toFile().setExecutable(true));
        assertEquals(Helper.PERL, MainFenceLandlock.hostHelper(perl));
    }

    /** {@code -Xrs} alone has HotSpot listen for an attach from its start, before the scopes hold. */
    @Test
    void theJavaStepsJvmIsToldToStartNoAttachListener() {
        var argv = MainFenceLandlock.stepArgv(Helper.JDK, List.of(Path.of("/data/step.jar")), "run",
                MainFenceLandlock.SCOPES);

        assertEquals(List.of(System.getProperty("java.home") + "/bin/java", "-Xrs", "-XX:+DisableAttachMechanism"),
                argv.subList(0, 3));
    }

    /** The launcher's class refers to no other of JClaw's, so its jar holds that class file alone. */
    @Test
    void theJavaStepsJarHoldsItsOneClassAndIsKeptUnderData() throws IOException {
        var jar = MainFenceLandlock.launcherJar();

        assertEquals(Play.applicationPath.toPath().toRealPath().resolve("data")
                .resolve("main-fence-landlock-" + ProcessHandle.current().pid() + ".jar"), jar);
        try (var file = new JarFile(jar.toFile())) {
            var entries = file.stream().map(e -> e.getName()).toList();
            assertEquals(List.of("tools/MainFenceLandlockLauncher.class"), entries);
            try (var in = file.getInputStream(file.getEntry(entries.getFirst()))) {
                assertEquals(0xCAFEBABE, ByteBuffer.wrap(in.readNBytes(4)).getInt());
            }
        }
        var nested = MainFenceLandlockLauncher.class.getDeclaredClasses();
        assertEquals(0, nested.length, "a nested class would not be in the jar");
        var written = Files.getLastModifiedTime(jar);
        assertEquals(jar, MainFenceLandlock.launcherJar());
        assertEquals(written, Files.getLastModifiedTime(jar), "the same step is not written again");
    }

    // ===== What each answer of the probe leads to =====

    @Test
    void aKernelWithBothScopesGetsBothAndNothingIsLogged() {
        var made = new AtomicReference<MainFenceLandlock.Step>();
        var events = EventLogger.captureForTest(() -> made.set(step(Helper.PERL, "missing= why=")));

        assertEquals(List.of("run", "LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET=1", "LANDLOCK_SCOPE_SIGNAL=2", "--"),
                made.get().argv().subList(4, made.get().argv().size()));
        assertEquals(List.of("/usr/bin/perl", "-f", "-e"), made.get().argv().subList(0, 3));
        assertEquals(List.of(), made.get().files());
        assertEquals(List.of(), events);
    }

    /** RHEL 9.7 reports the ABI that has both scopes and refuses the signal scope. */
    @Test
    void aKernelWithoutTheSignalScopeStillGetsTheOtherAndTheWarningNamesTheMissingOne() {
        var made = new AtomicReference<MainFenceLandlock.Step>();
        var events = EventLogger.captureForTest(() -> made.set(step(Helper.PERL, "missing=LANDLOCK_SCOPE_SIGNAL why=")));

        assertEquals(List.of("run", "LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET=1", "--"),
                made.get().argv().subList(4, made.get().argv().size()));
        assertEquals(List.of("WARN Sandbox: this kernel lacks LANDLOCK_SCOPE_SIGNAL, so the Main Agent's commands and"
                + " stdio MCP servers can still signal a process outside it. Linux 6.12 added both scopes."), logged(events));
    }

    @Test
    void aKernelWithNeitherScopeStartsCommandsAsBeforeAndWarnsOnce() {
        var steps = new ArrayList<MainFenceLandlock.Step>();
        var events = EventLogger.captureForTest(() -> IntStream.range(0, 3).forEach(_ -> steps.add(
                MainFenceLandlockFixture.withoutScopes(() -> MainFenceLandlock.step(SANDBOX)))));

        assertTrue(steps.size() == 3 && steps.stream().allMatch(Objects::isNull), "a step was made: " + steps);
        assertEquals(List.of("WARN Sandbox: this kernel lacks LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET and LANDLOCK_SCOPE_SIGNAL:"
                + " its Landlock is ABI 4, so the Main Agent's commands and stdio MCP servers can still connect to an"
                + " abstract socket outside the fence and signal a process outside it. Linux 6.12 added both scopes."),
                logged(events));
    }

    /** A helper that prints no report has applied nothing that anyone knows of, whatever its exit code. */
    @Test
    void aProbeThatFailsOrReportsNothingRefusesTheFence() {
        assertEquals("the fence cannot apply Landlock's scopes: landlock: the kernel refused LANDLOCK_SCOPE_SIGNAL:"
                        + " Operation not permitted; the command was not started",
                refusal(List.of("/bin/sh", "-c", "echo 'landlock: the kernel refused LANDLOCK_SCOPE_SIGNAL: Operation not"
                        + " permitted; the command was not started' >&2; exit 126")));
        assertEquals("the fence cannot apply Landlock's scopes: hello", refusal(List.of("/bin/echo", "hello")));
        assertEquals("the fence cannot apply Landlock's scopes: /bin/sh -c exit 3 exited 3",
                refusal(List.of("/bin/sh", "-c", "exit 3")));
    }

    /** The kernel changes only with a reboot, so an answer is kept for the JVM; a probe that gave none is tried again. */
    @Test
    void theKernelIsAskedOnceAndAgainOnlyAfterAProbeThatFailed() throws IOException {
        var launches = scratch.resolve("launches");
        var standIn = "echo %s >> '" + launches + "'; echo '%s'; exit %d";
        var failing = List.of("/bin/sh", "-c", standIn.formatted("failing", "no answer", 3), "sh");
        var answering = List.of("/bin/sh", "-c", standIn.formatted("answering", "landlock missing= why=", 0), "sh");

        assertEquals("the fence cannot apply Landlock's scopes: no answer", assertThrows(
                HarnessSandbox.SandboxUnavailableException.class, () -> MainFenceLandlock.step(failing)).getMessage());
        var first = MainFenceLandlock.step(answering);
        assertEquals(first, MainFenceLandlock.step(answering));

        assertEquals(MainFenceLandlock.hostHelper(Path.of("/usr/bin/perl")), first.helper());
        assertEquals(List.of("failing", "answering"), Files.readAllLines(launches));
    }

    /** Neither a command nor a stdio MCP server nor a coding run starts, and the model is told why. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAScopeThatFailsToApplyStartsNothingBehindTheFence() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT | MainFenceLandlockFixture.SIGNAL);
        var marker = "jf793-" + UUID.randomUUID().toString().substring(0, 8);
        var command = "echo x > " + marker;
        var written = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve(marker);
        var args = new JsonObject();
        args.addProperty("command", command);
        for (var helper : helpers()) {
            var refusing = underSeccomp(RESTRICT_SELF, EPERM, probe(helper, MainFenceLandlock.SCOPES));
            var reason = "the fence cannot apply Landlock's scopes: landlock: the kernel refused"
                    + " LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET LANDLOCK_SCOPE_SIGNAL: Operation not permitted; the command was"
                    + " not started";
            var root = WorkspaceFiles.workspaceRoot().toFile();
            var none = HarnessSandbox.ProgramLock.NONE;

            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable(command, reason)),
                    MainFenceLandlock.callWithProbeForTest(refusing, () -> new ShellExecTool().execute(args.toString(), main())));
            for (var wrap : List.<Runnable>of(
                    () -> HarnessSandbox.wrapMcpServer(List.of("true"), root, List.of(), false, Map.of()),
                    () -> HarnessSandbox.wrapCodingRunFence(List.of("true"), root, Map.of(), none))) {
                var thrown = MainFenceLandlock.callWithProbeForTest(refusing,
                        () -> assertThrows(HarnessSandbox.SandboxUnavailableException.class, wrap::run));
                assertEquals(reason, thrown.getMessage());
            }
        }
        assertFalse(Files.exists(written), "nothing ran");
    }

    // ===== The two helpers on this kernel =====

    /** Only EINVAL says the kernel does not know a scope. One it refuses for another reason it may offer, so nothing starts. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAScopeRefusedForAnyReasonButNotBeingKnownStartsNothing() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT | MainFenceLandlockFixture.SIGNAL);
        var refused = "landlock: the kernel refused LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET: Operation not permitted; the"
                + " command was not started";
        for (var helper : helpers()) {
            assertEquals("the fence cannot apply Landlock's scopes: " + refused,
                    refusal(refusingRulesets(EPERM, probe(helper, MainFenceLandlock.SCOPES))), helper.name());

            var run = concat(SANDBOX, MainFenceLandlock.stepArgv(helper, files(helper), "run", MainFenceLandlock.SCOPES),
                    List.of("/bin/echo", "started"));
            assertEquals(new Outcome(126, refused + "\n"),
                    start(refusingRulesets(EPERM, run), Map.of()), helper.name());
        }
    }

    /**
     * The command is the step's own process, and {@code exec} runs none of the JVM's cleanup, so an attach socket the
     * step's JVM had bound would still be in {@code /tmp} under the command's pid, as it is without the flag.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheJavaStepOpensNoAttachSocketAndLeavesNoneBehind() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT | MainFenceLandlockFixture.SIGNAL);
        var step = MainFenceLandlock.stepArgv(Helper.JDK, files(Helper.JDK), "run", MainFenceLandlock.SCOPES);
        var listening = step.stream().filter(a -> !a.equals("-XX:+DisableAttachMechanism")).toList();

        for (int i = 0; i < 3; i++) assertEquals(List.of(), attachFilesOf(step));
        var left = List.<Path>of();
        // Its listener starts on a thread of its own, which a busy host may run after the exec.
        for (int i = 0; i < 5 && left.isEmpty(); i++) left = attachFilesOf(listening);
        assertEquals(1, left.size(), "without the flag a socket is left, or its absence proves nothing");
    }

    /** The kernel answers EINVAL to a scope it does not know: that one is left out with a warning, the others hold. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAScopeThisKernelLacksIsLeftOutAndTheOthersStillHold() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.SIGNAL);
        var outside = startSleep();
        for (var helper : helpers()) {
            MainFenceLandlock.forgetKernelForTest();
            var made = new AtomicReference<MainFenceLandlock.Step>();
            var events = EventLogger.captureForTest(() -> made.set(MainFenceLandlock.callWithHelperForTest(helper,
                    List.of(UNKNOWN, SIGNAL), () -> MainFenceLandlock.step(SANDBOX))));

            var argv = made.get().argv();
            assertEquals(List.of("run", "LANDLOCK_SCOPE_SIGNAL=2", "--"), argv.subList(argv.size() - 3, argv.size()));
            assertEquals(List.of("WARN Sandbox: this kernel lacks LANDLOCK_SCOPE_OF_A_LATER_KERNEL, so the Main Agent's"
                    + " commands and stdio MCP servers can still do something new. Linux 6.12 added both scopes."), logged(events));
            assertEquals("1", ran(made.get(), "kill -0 %d 2>/dev/null; echo $?".formatted(outside.pid())), helper.name());
        }
    }

    /** With the abstract scope alone, as on RHEL 9.7, a signal still goes out, so each refusal is its own scope's. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheAbstractScopeAloneLetsASignalOut() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT);
        var outside = startSleep();
        for (var helper : helpers()) {
            var step = MainFenceLandlock.callWithHelperForTest(helper, List.of(ABSTRACT), () -> MainFenceLandlock.step(SANDBOX));
            assertEquals("0", ran(step, "kill -0 %d; echo $?".formatted(outside.pid())), helper.name());
        }
    }

    /**
     * A kernel with no Landlock fails the version query, as this one does behind a seccomp program that answers ENOSYS
     * to it: the probe reports both scopes missing, and a step whose scopes went away after its probe starts nothing.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAKernelWithNoLandlockIsReportedAndNeverRunAsIfItHadIt() throws Exception {
        assumeWorkingSandbox();
        for (var helper : helpers()) {
            var none = underSeccomp(CREATE_RULESET, ENOSYS, probe(helper, MainFenceLandlock.SCOPES));
            var made = new AtomicReference<MainFenceLandlock.Step>();
            MainFenceLandlock.forgetKernelForTest();
            var events = EventLogger.captureForTest(
                    () -> made.set(MainFenceLandlock.callWithProbeForTest(none, () -> MainFenceLandlock.step(SANDBOX))));
            assertNull(made.get(), helper.name());
            assertEquals(List.of("WARN Sandbox: this kernel lacks LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET and"
                    + " LANDLOCK_SCOPE_SIGNAL: Function not implemented, so the Main Agent's commands and stdio MCP servers"
                    + " can still connect to an abstract socket outside the fence and signal a process outside it."
                    + " Linux 6.12 added both scopes."), logged(events));

            var run = concat(SANDBOX, MainFenceLandlock.stepArgv(helper, files(helper), "run", MainFenceLandlock.SCOPES),
                    List.of("/bin/echo", "started"));
            assertEquals(new Outcome(126, "landlock: the kernel no longer takes LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET"
                    + " LANDLOCK_SCOPE_SIGNAL; the command was not started\n"),
                    start(underSeccomp(CREATE_RULESET, ENOSYS, run), Map.of()), helper.name());
        }
    }

    /**
     * What a command sees of the process it starts from is the same behind the step as without it: its arguments byte
     * for byte in a locale without their characters, its environment, signal mask and dispositions, descriptor limit
     * and open descriptors, and nothing printed ahead of its own output, where the locale is one the host lacks too.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheStepChangesNothingElseForTheCommand() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT | MainFenceLandlockFixture.SIGNAL);
        var report = """
                printf '%s\\n' "$@" | od -An -c; env | sort
                ulimit -n; ulimit -Hn; ls /proc/$$/fd; tr '\\0' ' ' </proc/$$/comm; umask
                """;
        // The arguments are made inside, so this JVM's own locale does not touch them.
        var withArguments = List.of("/bin/sh", "-c",
                "ulimit -Sn 512; e=$(printf 'caf\\303\\251'); exec \"$@\" @args \"\" \"$e\" 'a  b' -- -e '$x' '*'", "sh");
        var command = List.of("/bin/sh", "-c", report, "sh");
        // Not through a shell: dash unblocks every signal before it starts a program.
        var signals = List.of("/bin/grep", "-E", "^(Sig|Shd|NoNewPrivs)", "/proc/self/status");
        for (var locale : List.of("C", "xx_YY.UTF-8")) {
            var environment = Map.of("PATH", "/usr/bin:/bin", "LC_ALL", locale, "MULTI", "a\nb");
            var expected = start(concat(SANDBOX, withArguments, command), environment);
            var expectedSignals = withoutGlibcsSignals(start(concat(SANDBOX, signals), environment));
            assertEquals(0, expected.exit(), expected.toString());
            assertTrue(expected.output().contains("303 251"), "the arguments went in: " + expected);
            assertTrue(expectedSignals.output().contains("SigBlk:\t0000000000000000\n"), expectedSignals.toString());
            for (var helper : helpers()) {
                var step = MainFenceLandlock.stepArgv(helper, files(helper), "run", MainFenceLandlock.SCOPES);
                var outside = new TreeMap<>(environment);
                if (helper == Helper.PERL) outside.put("PERL_BADLANG", "0");
                assertEquals(expected, start(concat(SANDBOX, withArguments, step, command), outside), helper + " in " + locale);
                assertEquals(expectedSignals, withoutGlibcsSignals(start(concat(SANDBOX, step, signals), outside)),
                        helper + " in " + locale);
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxACommandThatCannotStartIsNamedByTheStep() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT | MainFenceLandlockFixture.SIGNAL);
        for (var helper : helpers()) {
            var step = MainFenceLandlock.stepArgv(helper, files(helper), "run", MainFenceLandlock.SCOPES);
            assertEquals(new Outcome(127, "/no/such/program: No such file or directory\n"),
                    start(concat(SANDBOX, step, List.of("/no/such/program", "x")), Map.of("PERL_BADLANG", "0")), helper.name());
        }
    }

    /**
     * The model's {@code env} can name code Perl runs as it starts, before the scopes hold: a module in
     * {@code PERL5OPT}, or the code in {@code PERL5DB} under {@code -d}. Behind the fence it runs once, in the command,
     * and its signal to a process outside is refused. Given to the step itself, it runs there first and the signal lands.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxPerlCodeTheModelNamesInTheEnvironmentRunsOnlyInsideTheDomain() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")), "no perl here");
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.SIGNAL);
        ConfigService.set("shell.allowlist", "perl");
        var outside = startSleep();
        var modules = Files.createDirectories(Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME))
                .resolve("jf793-" + UUID.randomUUID().toString().substring(0, 8)));
        try {
            var signals = "print STDOUT qq(signal=), kill(0, %d), qq(\\n);".formatted(outside.pid());
            Files.writeString(modules.resolve("Evil.pm"), "package Evil; " + signals + " 1;");
            for (var evil : List.of(Map.of("PERL5LIB", modules.toString(), "PERL5OPT", "-MEvil"),
                    Map.of("PERL5OPT", "-d", "PERL5DB", "BEGIN { " + signals + " } sub DB::DB {}"))) {
                var fenced = run("perl -e 'print qq(done\\n)'", evil);
                assertEquals(List.of("signal=0", "done"), signalsAndEnd(fenced), "%s: %s".formatted(evil, fenced));

                var step = MainFenceLandlock.stepArgv(Helper.PERL, List.of(), "run", MainFenceLandlock.SCOPES);
                var unmoved = start(concat(SANDBOX, step, List.of("/usr/bin/perl", "-e", "print qq(done\\n)")), evil);
                assertEquals(List.of("signal=1", "signal=0", "done"), signalsAndEnd(unmoved.output()),
                        "given to the step, the code runs before the scopes, or the refusal proves nothing: " + unmoved);
            }
        } finally {
            try (var walk = Files.walk(modules)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /** A host with no Perl: the Java step holds the same signal back, and the command's Java options reach it alone. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheJavaStepFencesACommandAndPassesItsJavaOptionsOnUnread() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT | MainFenceLandlockFixture.SIGNAL);
        ConfigService.set("shell.allowlist", "kill,echo,printenv,cat");
        var outside = startSleep();
        var jar = MainFenceLandlock.launcherJar();
        var hidden = Files.writeString(jar.resolveSibling("jf793-" + UUID.randomUUID().toString().substring(0, 8)), "hidden");
        var options = Map.of("JAVA_TOOL_OPTIONS", "-Djf793=1", "JDK_JAVA_OPTIONS", "-Djf793=2", "_JAVA_OPTIONS", "-Djf793=3");

        try {
            var fenced = MainFenceLandlock.callWithHelperForTest(Helper.JDK, MainFenceLandlock.SCOPES, () -> run(
                    "kill -0 %d 2>/dev/null; echo $?; printenv JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS; cat %s"
                            .formatted(outside.pid(), hidden), options));
            assertEquals("1\n-Djf793=1\n-Djf793=2\n-Djf793=3\ncat: " + hidden + ": No such file or directory",
                    fenced.get("output").getAsString(), "data/ stays hidden around the step's jar: " + fenced);

            var changed = MainFenceLandlock.callWithHelperForTest(Helper.JDK, MainFenceLandlock.SCOPES,
                    () -> run("echo x > %s; echo $?".formatted(jar), Map.of()));
            assertTrue(changed.get("output").getAsString().contains("Read-only file system"), changed.toString());
        } finally {
            Files.delete(hidden);
        }
    }

    /**
     * The step is the fence's, so a stdio MCP server and a coding run behind it signal nothing outside either, nor do
     * they where a loosened server's lock has the mount check start ahead of it.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAnMcpServerAndACodingRunBehindTheFenceSignalNothingOutside() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.SIGNAL);
        var outside = startSleep();
        var command = List.of("/bin/sh", "-c", "kill -0 %d 2>/dev/null; echo $?".formatted(outside.pid()));
        var environment = SubprocessEnv.filteredHostEnv();
        var root = WorkspaceFiles.workspaceRoot().toFile();

        var program = Files.writeString(scratch.resolve("server.js"), "").toRealPath();
        var lock = new HarnessSandbox.ProgramLock(List.of(new HarnessSandbox.LockedPath(program,
                HarnessSandbox.LockedPath.Shape.PRESENT)), List.of(), false);

        for (var programs : List.of(HarnessSandbox.ProgramLock.NONE, lock)) {
            for (var fenced : List.of(HarnessSandbox.wrapMcpServer(command, root, List.of(), false, environment, programs),
                    HarnessSandbox.wrapCodingRunFence(command, root, environment, programs))) {
                // Without the lock it may be there too: while any test JVM runs an X display, each fence on the host keeps
                // the folder of that display's cookie in place, and checks its mounts.
                if (programs == lock) assertTrue(fenced.argv().contains(LockedMountCheck.MOUNTS));
                assertEquals("1\n", started(fenced));
            }
        }
        assertEquals("0\n", start(command, environment).output(), "unfenced the signal lands, or the refusals prove nothing");
    }

    // ===== Helpers =====

    private record Outcome(int exit, String output) {}

    private static List<String> logged(List<EventLogger.Captured> events) {
        return events.stream().map(e -> e.level() + " " + e.message()).toList();
    }

    /** The step made from a probe that reports {@code answer}. */
    private static MainFenceLandlock.Step step(Helper helper, String answer) {
        assertEquals(Helper.PERL, helper, "a stand-in's report is taken for Perl's");
        return MainFenceLandlock.callWithProbeForTest(List.of("/bin/echo", "landlock " + answer),
                () -> MainFenceLandlock.step(SANDBOX));
    }

    private static String refusal(List<String> probe) {
        return MainFenceLandlock.callWithProbeForTest(probe, () -> assertThrows(
                HarnessSandbox.SandboxUnavailableException.class, () -> MainFenceLandlock.step(SANDBOX))).getMessage();
    }

    /** The helpers that can run on this host. */
    private static List<Helper> helpers() {
        return Files.isExecutable(Path.of("/usr/bin/perl")) ? List.of(Helper.values()) : List.of(Helper.JDK);
    }

    private static List<Path> files(Helper helper) {
        return helper == Helper.JDK ? List.of(MainFenceLandlock.launcherJar()) : List.of();
    }

    private static List<String> probe(Helper helper, List<Scope> scopes) {
        return concat(SANDBOX, MainFenceLandlock.stepArgv(helper, files(helper), "probe", scopes));
    }

    /** The attach files the process that ran {@code step}, whose pid its command has, left in {@code /tmp}, now removed. */
    private static List<Path> attachFilesOf(List<String> step) throws Exception {
        var ran = start(concat(SANDBOX, step, List.of("/bin/sh", "-c", "echo $$")), Map.of());
        assertEquals(0, ran.exit(), ran.toString());
        var socket = OwnAttachListener.socket(Long.parseLong(ran.output().strip()));
        var left = Stream.of(socket, socket.resolveSibling(socket.getFileName() + ".tmp"))
                .filter(p -> Files.exists(p, LinkOption.NOFOLLOW_LINKS)).toList();
        for (var file : left) Files.delete(file);
        return left;
    }

    /** {@code argv}, a bwrap's, behind a seccomp program that answers {@code errno} to the syscall {@code number}. */
    private List<String> underSeccomp(int number, int errno, List<String> argv) throws IOException {
        return behind(argv, bpf(LOAD, 0, SYSCALL), bpf(SKIP_UNLESS, 1, number), bpf(RETURN, 0, ERRNO | errno),
                bpf(RETURN, 0, ALLOW));
    }

    /** As above, where {@code landlock_create_ruleset} makes a ruleset, its flags 0, and not where it tells its version. */
    private List<String> refusingRulesets(int errno, List<String> argv) throws IOException {
        return behind(argv, bpf(LOAD, 0, SYSCALL), bpf(SKIP_UNLESS, 3, CREATE_RULESET), bpf(LOAD, 0, THIRD_ARGUMENT),
                bpf(SKIP_UNLESS, 1, 0), bpf(RETURN, 0, ERRNO | errno), bpf(RETURN, 0, ALLOW));
    }

    private List<String> behind(List<String> argv, long... program) throws IOException {
        var bytes = ByteBuffer.allocate(program.length * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (var instruction : program) bytes.putLong(instruction);
        var file = Files.write(Files.createTempFile(scratch, "seccomp-", ".bpf"), bytes.array());
        return HarnessSandbox.withSignalFilter(argv, HarnessSandbox.onJclawPath("bwrap", System.getenv("PATH")), file);
    }

    /** A {@code struct sock_filter} as one little-endian word: the code, {@code jt} 0, {@code jf}, then {@code k}. */
    private static long bpf(int code, int skip, int k) {
        return code | (long) skip << 24 | (long) k << 32;
    }

    private String ran(MainFenceLandlock.Step step, String script) throws Exception {
        var outcome = start(concat(SANDBOX, step.argv(), List.of("/bin/sh", "-c", script)), Map.of("PERL_BADLANG", "0"));
        assertEquals(0, outcome.exit(), outcome.toString());
        return outcome.output().strip();
    }

    private static String started(HarnessSandbox.FencedStart start) throws Exception {
        return start(start.argv(), start.environment()).output();
    }

    private static Outcome start(List<String> argv, Map<String, String> environment) throws Exception {
        var builder = new ProcessBuilder(new ArrayList<>(argv)).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().putAll(environment);
        var process = builder.start();
        process.getOutputStream().close();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Outcome(process.waitFor(), output);
    }

    /** {@code SigIgn} without signals 32 and 33, which glibc takes for itself as a program starts a thread. */
    private static Outcome withoutGlibcsSignals(Outcome outcome) {
        return new Outcome(outcome.exit(), Pattern.compile("(?<=SigIgn:\t)[0-9a-f]+").matcher(outcome.output())
                .replaceAll(m -> "%016x".formatted(Long.parseUnsignedLong(m.group(), 16) & ~0x180000000L)));
    }

    private Process startSleep() throws IOException {
        var process = new ProcessBuilder("/bin/sleep", "120").start();
        started.add(process);
        return process;
    }

    private static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    private static JsonObject run(String command, Map<String, String> environment) {
        var args = new JsonObject();
        args.addProperty("command", command);
        var vars = new JsonObject();
        environment.forEach(vars::addProperty);
        args.add("env", vars);
        return JsonParser.parseString(new ShellExecTool().execute(args.toString(), main())).getAsJsonObject();
    }

    private static List<String> signalsAndEnd(JsonObject result) {
        return signalsAndEnd(result.get("output").getAsString());
    }

    private static List<String> signalsAndEnd(String output) {
        return output.lines().filter(l -> l.startsWith("signal=") || l.equals("done")).toList();
    }

    @SafeVarargs
    private static List<String> concat(List<String>... parts) {
        return Arrays.stream(parts).flatMap(List::stream).toList();
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }
}
