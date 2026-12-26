package tools;

import org.jspecify.annotations.Nullable;
import play.Play;
import services.EventLogger;
import services.ExecutableProbeSupport;
import utils.SubprocessEnv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.regex.Pattern;

/**
 * The step that puts the Main Agent's Linux fence in a Landlock domain (JF-793): a program inside bwrap, ahead of
 * anything of the command's, which applies the kernel's scopes to itself and becomes the command. bwrap has no option
 * for Landlock, and a JVM runs no code of its own in a child before its {@code exec}, so a program inside the fence has
 * to. Only {@link LockedMountCheck} goes ahead of it, JClaw's own too, while an MCP server is loosened.
 *
 * <p>The scopes close what no mount hides while the fence shares the network and the PID namespace: a connection to an
 * abstract socket a process outside listens on, X's and a session bus's among them, and a signal to a process outside,
 * JClaw's threads included, whose ids {@link MainFenceSignalFilter} cannot know (JF-706). Each command gets a domain
 * of its own, so neither does one command signal what an earlier one left running, which {@code exec} stops from
 * outside. A socket at a path stays in reach, whoever listens on it: no scope covers it.
 *
 * <p>A kernel is asked for each scope alone, never judged by its version: Linux 6.12 has both (Landlock ABI 6), while
 * RHEL 9.7 reports that ABI and refuses the signal scope. One the kernel lacks is logged once and left out. One it
 * takes and then fails to apply refuses the run, since only a defect here or a changed host leads there.
 */
public final class MainFenceLandlock {

    /**
     * A scope of Landlock's.
     *
     * @param name   the kernel's name for it, in {@code linux/landlock.h}
     * @param bit    its bit in {@code struct landlock_ruleset_attr}'s {@code scoped}
     * @param reach  what a command can still do where the kernel lacks it
     */
    public record Scope(String name, long bit, String reach) {}

    public static final List<Scope> SCOPES = List.of(
            new Scope("LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET", 1, "connect to an abstract socket outside the fence"),
            new Scope("LANDLOCK_SCOPE_SIGNAL", 2, "signal a process outside it"));

    /** perl-base, which Debian and Ubuntu mark essential, has it; a minimal RHEL or Alpine install may not. */
    private static final Path PERL = Path.of("/usr/bin/perl");

    /**
     * The step in Perl, passed as an argument, so no file holds it. It loads no module, since a module's folder may be
     * one the model writes to. {@code argv}: {@code probe} or {@code run}, each scope as {@code <name>=<bit>},
     * {@code --}, then the command. A scope is missing where the version query fails, where the ABI is below 6, and
     * where the kernel answers EINVAL to it. {@code run} is passed only what {@code probe} found, so one missing there
     * is refused too. Each ruleset's descriptor is close-on-exec. {@link MainFenceLandlockLauncher} is the same step in
     * Java.
     */
    private static final String PERL_STEP = """
            my ($mode, $abi) = (shift, syscall(444, 0, 0, 1));
            my $none = $abi < 0 ? "$!" : $abi < 6 ? "its Landlock is ABI $abi" : "";
            my ($scoped, @taken, @missing) = (0);
            sub refuse { print STDERR "landlock: @_; the command was not started\\n"; exit 126 }
            while ((my $scope = shift) ne "--") {
                my ($name, $bit) = split /=/, $scope;
                my $fd = $none ? -1 : syscall(444, pack("Q3", 0, 0, $bit), 24, 0);
                if ($fd >= 0) { $scoped += $bit; push @taken, $name }
                elsif ($none || $! == 22) { push @missing, $name }
                else { refuse("the kernel refused $name: $!") }
            }
            refuse("the kernel no longer takes @missing") if @missing && $mode eq "run";
            if (@taken) {
                my $fd = syscall(444, pack("Q3", 0, 0, $scoped), 24, 0);
                refuse("the kernel refused @taken: $!") if $fd < 0 || syscall(446, $fd, 0) < 0;
            }
            if ($mode eq "probe") { print "landlock missing=", join(",", @missing), " why=$none\\n"; exit 0 }
            delete $ENV{PERL_BADLANG};
            exec { $ARGV[0] } @ARGV;
            print STDERR "$ARGV[0]: $!\\n";
            exit 127;
            """;

    /** What {@code probe} prints, on a line of its own. */
    private static final Pattern REPORT = Pattern.compile("(?m)^landlock missing=(\\S*) why=(.*)$");

    /** The program that applies the scopes; neither ships as a native file. */
    public enum Helper {
        /** Perl's core {@code syscall()}: under 1 ms a command in the dev image, 3–7 ms in JF-783's spike. */
        PERL,
        /** JClaw's own Java through the FFM API: 55 ms a command in the dev image, 84–94 ms in JF-783's spike. */
        JDK;

        /**
         * Whether the helper reads {@code variable} as it starts, before the scopes hold: code or options the model put
         * there would run or change the step first (measured with {@code PERL5OPT} naming a module, or {@code -d} with
         * the code in {@code PERL5DB}). Every {@code PERL} name is taken, so one a later Perl reads is too.
         */
        public boolean reads(String variable) {
            return switch (this) {
                case PERL -> variable.startsWith("PERL");
                case JDK -> JAVA_OPTION_VARIABLES.contains(variable);
            };
        }

        /**
         * What the helper starts with in place of the variables it {@link #reads}. Perl prints a warning of several
         * lines, into every command's output, where {@code LC_ALL} names a locale the host lacks, unless this one is 0;
         * the step takes it out of the command's environment again.
         */
        Map<String, String> environment() {
            return this == PERL ? Map.of("PERL_BADLANG", "0") : Map.of();
        }
    }

    private static final Set<String> JAVA_OPTION_VARIABLES = Set.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS");

    /**
     * How a fenced command starts in its domain.
     *
     * @param argv   what goes ahead of the command, as bwrap's program
     * @param helper the program it starts, whose variables the command gets only from inside
     * @param files  JClaw's own files it reads, which the fence must open read-only
     */
    public record Step(List<String> argv, Helper helper, List<Path> files) {

        /** {@code command} behind this step. */
        List<String> before(List<String> command) {
            var out = new ArrayList<>(argv);
            out.addAll(command);
            return List.copyOf(out);
        }
    }

    /** What the probe found the kernel to take, and the helper that asked it. */
    private record Taken(Helper helper, List<Scope> scopes) {}

    /** Set by the first probe that ran: the kernel changes only with a reboot. A failed probe is tried again. */
    @SuppressWarnings("java:S3077") // an immutable record replaced whole
    private static volatile @Nullable Taken taken;

    private static final AtomicBoolean MISSING_LOGGED = new AtomicBoolean();

    /** What a test puts in place of the host's helper, the scopes asked for and, unless null, the probe. */
    private record Setup(Helper helper, List<Scope> scopes, @Nullable List<String> probe) {}

    private static final ScopedValue<Setup> SETUP_FOR_TEST = ScopedValue.newInstance();

    private MainFenceLandlock() {}

    /**
     * The step for the next fenced command, or null where the kernel takes no scope, so the command starts as it did
     * before Landlock. Public so a test can take each on any host, with a stand-in for the probe.
     *
     * @param sandbox bwrap's argv up to its command, as the fence starts it, for the once-per-JVM probe
     * @throws HarnessSandbox.SandboxUnavailableException when a scope the kernel offers cannot be applied, or the
     *         helper cannot start, which leaves that unknown
     */
    public static @Nullable Step step(List<String> sandbox) {
        var forTest = SETUP_FOR_TEST.isBound() ? SETUP_FOR_TEST.get() : null;
        var helper = forTest == null ? hostHelper(PERL) : forTest.helper();
        var files = helper == Helper.JDK ? List.of(launcherJar()) : List.<Path>of();
        var known = taken;
        if (forTest != null || known == null || known.helper() != helper) {
            known = new Taken(helper, probe(sandbox, helper, files, forTest));
            if (forTest == null) taken = known;
        }
        return known.scopes().isEmpty() ? null
                : new Step(stepArgv(helper, files, "run", known.scopes()), helper, files);
    }

    /** Which helper a host gets: Perl, the faster, where {@code perl} is a program. Public so a test can ask for both. */
    public static Helper hostHelper(Path perl) {
        return Files.isRegularFile(perl) && Files.isExecutable(perl) ? Helper.PERL : Helper.JDK;
    }

    /** The scopes the kernel takes, each applied once in the probe, and one warning a JVM for those it lacks. */
    private static List<Scope> probe(List<String> sandbox, Helper helper, List<Path> files, @Nullable Setup forTest) {
        var asked = forTest == null ? SCOPES : forTest.scopes();
        var argv = probeArgv(sandbox, helper, files, asked, SubprocessEnv.filteredHostEnv());
        if (forTest != null && forTest.probe() != null) argv = forTest.probe();
        var probe = ExecutableProbeSupport.probeCapturing(argv, "");
        var report = REPORT.matcher(Objects.requireNonNullElse(probe.output(), ""));
        if (!probe.available() || !report.find()) {
            throw new HarnessSandbox.SandboxUnavailableException(
                    "the fence cannot apply Landlock's scopes: " + HarnessSandbox.failureLine(probe));
        }
        var names = List.of(report.group(1).split(","));
        var missing = asked.stream().filter(s -> names.contains(s.name())).toList();
        if (!missing.isEmpty() && MISSING_LOGGED.compareAndSet(false, true)) {
            var why = report.group(2).isEmpty() ? "" : ": " + report.group(2);
            EventLogger.warn("tool", ("Sandbox: this kernel lacks %s%s, so the Main Agent's commands and stdio MCP servers"
                    + " can still %s. Linux 6.12 added both scopes.").formatted(
                    String.join(" and ", missing.stream().map(Scope::name).toList()), why,
                    String.join(" and ", missing.stream().map(Scope::reach).toList())));
        }
        return asked.stream().filter(s -> !missing.contains(s)).toList();
    }

    /**
     * The probe with the step's environment in place of the values {@code jclawEnvironment} holds, as a fenced command's
     * step starts; public so a test can pin it.
     */
    public static List<String> probeArgv(List<String> sandbox, Helper helper, List<Path> files, List<Scope> scopes,
                                         Map<String, String> jclawEnvironment) {
        var argv = new ArrayList<>(List.of("/usr/bin/env"));
        jclawEnvironment.keySet().stream().filter(helper::reads).sorted()
                .forEach(name -> argv.addAll(List.of("-u", name)));
        helper.environment().forEach((name, value) -> argv.add(name + "=" + value));
        argv.addAll(sandbox);
        argv.addAll(stepArgv(helper, files, "probe", scopes));
        return List.copyOf(argv);
    }

    /** The helper's argv up to the command; public so a test can run one on the kernel. */
    public static List<String> stepArgv(Helper helper, List<Path> files, String mode, List<Scope> scopes) {
        var argv = new ArrayList<>(switch (helper) {
            // -f: no sitecustomize.pl, which a Perl built for one runs first.
            case PERL -> List.of(PERL.toString(), "-f", "-e", PERL_STEP);
            case JDK -> javaArgv(files.getFirst());
        });
        argv.add(mode);
        for (var scope : scopes) argv.add(scope.name() + "=" + scope.bit());
        argv.add("--");
        return List.copyOf(argv);
    }

    /**
     * The JDK step's launch. It execs the command from its own process, so nothing it changes there may reach the
     * command: {@code -Xrs} leaves SIGQUIT unblocked, {@code -MaxFDLimit} the descriptor limit as it is. Under
     * {@code -Xrs} HotSpot starts its attach listener with the JVM, so {@code DisableAttachMechanism} goes with it: no
     * other process attaches to the step, and no socket of its stays in {@code /tmp}. No warning of the VM's goes to the
     * standard output, which for an MCP server is the protocol.
     */
    private static List<String> javaArgv(Path jar) {
        return List.of(System.getProperty("java.home") + "/bin/java", "-Xrs", "-XX:+DisableAttachMechanism",
                "-XX:-MaxFDLimit", "-XX:+UseSerialGC", "-Xmx32m", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData",
                "-Xlog:disable", "-XX:+DisplayVMOutputToStderr", "--enable-native-access=ALL-UNNAMED", "-cp",
                jar.toString(), MainFenceLandlockLauncher.class.getName());
    }

    /**
     * The JDK step alone in a jar under {@code data/}: in development Play holds the compiled classes in memory, so no
     * file has them, and a class path of all of JClaw's classes would slow every command's start. Public so a test can
     * read it on any host.
     */
    public static Path launcherJar() {
        try {
            var name = MainFenceLandlockLauncher.class.getName();
            var bytes = new ByteArrayOutputStream();
            try (var jar = new JarOutputStream(bytes)) {
                var entry = new JarEntry(name.replace('.', '/') + ".class");
                entry.setTime(0); // so the content is the same each time, and the file is written once
                jar.putNextEntry(entry);
                jar.write(classFile(name));
            }
            return MainFenceFiles.keep(Play.applicationPath.toPath().toRealPath().resolve("data"),
                    "main-fence-landlock-", ".jar", bytes.toByteArray());
        } catch (IOException e) {
            throw new HarnessSandbox.SandboxUnavailableException("the fence cannot write its Landlock step: " + e.getMessage());
        }
    }

    /** The class file Play loaded {@code name} from: precompiled in a jar or a folder, or compiled in memory. */
    private static byte[] classFile(String name) throws IOException {
        if (!Play.usePrecompiled) {
            var compiled = Play.classes.getApplicationClass(name);
            if (compiled == null || compiled.javaByteCode == null) throw new IOException("no class file for " + name);
            return compiled.javaByteCode;
        }
        var jar = Play.classes.precompiledJar();
        if (jar == null) {
            return Files.readAllBytes(Play.applicationPath.toPath().resolve("precompiled/java")
                    .resolve(name.replace('.', '/') + ".class"));
        }
        try {
            var code = jar.read(name);
            if (code == null) throw new IOException("no class file for " + name);
            return code;
        } finally {
            jar.close(); // Play lets go of it after the start, so an upgrade can replace it
        }
    }

    /**
     * Test seam (JF-793): run {@code body} with {@code helper} asking the kernel for {@code scopes} in place of this
     * host's helper and {@link #SCOPES}, probed each time and with nothing kept, so a test takes the JDK step on a host
     * with Perl, and a real kernel's answer to a scope it lacks. {@code CapabilityRulesTest} fails the build if
     * anything in {@code app/} calls it.
     */
    public static <T> T callWithHelperForTest(Helper helper, List<Scope> scopes, Supplier<T> body) {
        return ScopedValue.where(SETUP_FOR_TEST, new Setup(helper, List.copyOf(scopes), null)).call(body::get);
    }

    /**
     * Test seam (JF-793): as {@link #callWithHelperForTest}, with {@code probe} launched in place of the probe, so a
     * test takes what an older kernel, or one that fails to apply a scope it offers, answers on any kernel.
     */
    public static <T> T callWithProbeForTest(List<String> probe, Supplier<T> body) {
        return ScopedValue.where(SETUP_FOR_TEST, new Setup(Helper.PERL, SCOPES, List.copyOf(probe))).call(body::get);
    }

    /** Test seam (JF-793): the next step asks the kernel, and logs a scope it lacks, as the first of a JVM does. */
    public static void forgetKernelForTest() {
        taken = null;
        MISSING_LOGGED.set(false);
    }
}
