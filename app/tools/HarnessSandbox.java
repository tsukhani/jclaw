package tools;

import agents.DangerousActionGate;
import agents.SkillLoader;
import agents.ToolContext;
import com.sun.security.auth.module.UnixSystem;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.ConfigService;
import services.EventLogger;
import services.ExecutableProbeSupport;
import services.GitCheckout;
import services.JavaRuntimeService;
import services.KeptSkillFiles;
import services.OwnAttachListener;
import services.UpgradeService;
import services.WorkspaceFiles;
import services.database.DatabaseService;
import services.secrets.SecretProxy;
import utils.AppClock;
import utils.BuiltInSkills;
import utils.ChannelOriginTrust;
import utils.OwnFolders;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;
import utils.UnixFileType;
import utils.WorkspacePathGuard;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * JCLAW-672: opt-in OS sandbox around a coding-harness process. When enabled
 * ({@code subagent.acp.sandbox=true}, or JCLAW-709's {@code =untrusted} for
 * untrusted-origin runs only), the resolved harness argv is wrapped so
 * the process can write only inside its session directory and cannot read the
 * operator's secrets (~/.ssh, other apps' tokens, arbitrary home files). The
 * harness's own declared state paths (see {@link HarnessAdapter#sandboxAllowances})
 * are the only extra grants — so even the unavoidable "harness reads its own
 * credentials" exposure is scoped to exactly those paths.
 *
 * <p>Two platforms, one model (allow reads broadly, writes narrowly):
 * <ul>
 *   <li><b>macOS</b> — {@code sandbox-exec -p '<profile>' <argv>} with an inline
 *       Seatbelt profile (no temp file): allow-default, deny all writes except
 *       the session dir + {@code /private/tmp} + {@code /private/var/folders} +
 *       {@code /dev}, deny reads of the enumerated secret paths, and deny reads and
 *       writes of JClaw's own state ({@link SandboxHiddenRoots}).</li>
 *   <li><b>Linux</b> — {@code bwrap --ro-bind / / --dev /dev --tmpfs /tmp --proc /proc
 *       --tmpfs $HOME --bind <writeRoot> <writeRoot> [--ro-bind-try <allowance> <allowance>]*
 *       [--tmpfs <hidden root>]* <argv>}: the visible filesystem is built from nothing, so
 *       secrets are ABSENT rather than merely denied (allowlist-by-construction). Mount order is
 *       load-bearing — see {@link #linuxArgv}.</li>
 * </ul>
 *
 * <p><b>Fails closed.</b> When the sandbox applies but cannot start here (native Windows, WSL1,
 * {@code sandbox-exec} missing from PATH, or a {@code bwrap} that cannot create its namespaces —
 * {@link #availability} launches it to find out), {@link #wrap} throws and the caller aborts the run
 * rather than launching unsandboxed.
 *
 * <p>A coding harness keeps the network, since it needs its model API. A native tool's run loses it
 * under {@link #SHELL_NETWORK_KEY}{@code =deny}: bwrap's {@code --unshare-net}, or a Seatbelt
 * {@code (deny network*)}, which refuses local Unix sockets too because no confined tool needs one.
 *
 * <p>JCLAW-1153: the same two profile builders also confine native tools that
 * spawn processes, under their own tri-state key — see {@link #SHELL_SANDBOX_KEY}
 * and the {@code allowances}-taking {@link #wrap} overload. Those callers pass an
 * explicit allowance list instead of a {@link HarnessAdapter}; everything below
 * the key is shared, so the two boundaries cannot drift apart.
 *
 * <p>JF-165: an agent whose parent chain does not end at {@code main} runs {@code exec} through
 * {@link #wrapCustomAgentShell} whatever the key says, and on macOS its profile hides {@code $HOME}
 * as well; {@link #SHELL_SANDBOX_KEY} governs only {@code main}'s and its copies' {@code exec}. That run
 * also cannot attach to a JVM outside it, and with the network allowed it still reaches no local service
 * through a socket file outside its workspace and its own temp and runtime folders, nor moves one into
 * them: {@link #customAgentMacosProfile}, {@link #inOwnUserNamespace}, {@link #linuxOwnRuntime}. Nor does a
 * signal from it reach a process outside the run (JF-303): a Seatbelt rule on macOS, a PID namespace and a
 * session of its own on Linux ({@link LinuxPids}).
 *
 * <p>JF-380: a script's interpreter runs through {@link #wrapScript}, for every agent and whatever any key
 * says: no network, writes only to its scratch folder, and of JClaw's folders and {@code $HOME} it reads only
 * the interpreter's own.
 *
 * <p>JF-682: a run either key confines can neither attach to JClaw's own JVM nor signal a process outside it. On macOS
 * it attaches to no JVM but those it starts, has LaunchServices start no app ({@code open}, JF-695), and reaches only
 * the Unix sockets outside it that a harness declares and name resolution's, {@link #keyConfinedMacosProfile}; on Linux
 * the services under {@code /run} are out of its reach, {@link #linuxArgv(List, File, List, String, List, LinuxPids)}.
 * JClaw's memory holds what the hidden folders hide.
 */
public final class HarnessSandbox {

    /**
     * {@code subagent.acp.sandbox} — tri-state, {@code false} by default. A run it does not confine starts behind
     * {@link #wrapCodingRunFence}, which hides only JClaw's secret folders, so it can work on JClaw's own code as a
     * developer's session does; a run it confines writes only its own folder and reaches neither the secret folders nor
     * JClaw's own {@code .git} and {@code .claude} (JF-1241):
     * <ul>
     *   <li>{@code false} — confine no run (the shipped default).</li>
     *   <li>{@code true} — confine EVERY acp run.</li>
     *   <li>{@code untrusted} — JCLAW-709: confine only runs whose ORIGIN is not
     *       the operator's own web chat or voice mode (inbound Telegram/Slack, the
     *       prompt-injection surface), leaving the operator's own runs behind the fence alone.</li>
     * </ul>
     */
    public static final String ACP_SANDBOX_KEY = "subagent.acp.sandbox";

    /**
     * {@code shell.sandbox} — JCLAW-1153: the same tri-state, same {@code false}
     * default, for native tools that spawn processes ({@code main}'s {@code exec} — a custom
     * agent's is always confined — and the {@code diarize_audio} and {@code LlmAudio} ffmpeg runs). Deliberately a SECOND key rather
     * than a reuse of {@link #ACP_SANDBOX_KEY}: an operator confining a coding
     * harness has not thereby asked to confine every shell command, and a shell run
     * writes to the agent workspace where a harness run writes to a session dir.
     */
    public static final String SHELL_SANDBOX_KEY = "shell.sandbox";

    /**
     * {@code shell.sandbox.network} — {@code allow} (also absent or blank) or {@code deny}. Read only for a
     * run confined under {@link #SHELL_SANDBOX_KEY} or by {@link #wrapCustomAgentShell}: a native tool needs
     * no network, and with it a guest's {@code exec} could send the workspace out.
     */
    public static final String SHELL_NETWORK_KEY = "shell.sandbox.network";

    /**
     * {@code shell.sandbox.homeReads} — extra folders under {@code $HOME}, comma-separated ({@code ~/} allowed),
     * that a custom agent's {@code exec} may read, read-only, though its home folder is hidden: a toolchain
     * whose real files sit outside the {@code PATH} folders, such as {@code ~/.local/share/uv}. Empty by default.
     * The secret folders and JClaw's own directories stay denied whatever it lists.
     */
    public static final String HOME_READS_KEY = "shell.sandbox.homeReads";

    private static final String BWRAP = "bwrap";
    /** What ends a refusal of a workspace a link leads elsewhere: what the operator changes. */
    public static final String REPLACE_THE_LINK = ". Replace the link with a real folder";
    private static final String SANDBOX_EXEC = "sandbox-exec";
    private static final String UNSHARE_USER = "--unshare-user";

    /**
     * Everything that changes what is at a path. {@code file-write*} leaves out a mount, which shows another folder there
     * (measured on macOS 27.3, with a disk image and with devfs).
     */
    private static final String MAC_ANY_CHANGE = "file-write* file-mount";

    /** What to change where {@link #folderRefused} refuses a coding run a folder it could give up. */
    private static final String FOLDER_OF_ITS_OWN =
            "Give the run a folder of its own, such as a project folder, and start it again";

    /** What keeps a run's signals inside it: see {@link LinuxPids}. */
    private static final List<String> OWN_PIDS_AND_SESSION = List.of("--unshare-pid", "--new-session");

    /**
     * A signal from the run reaches only the processes of that run: {@code same-sandbox} is one
     * {@code sandbox-exec} launch. So {@code kill} fails with EPERM for every signal, 0 included, at a
     * process of the operator's, at another agent's, and at one an earlier run of the same agent left in the
     * background, which {@code exec} stops for the agent from outside the sandbox
     * ({@code services.BackgroundProcesses}). SIGQUIT is among them, the first step of HotSpot's attach
     * handshake: it starts a JVM's attach listener.
     */
    private static final String MAC_DENY_SIGNALS_OUTSIDE = "(deny signal (require-not (target same-sandbox)))\n";

    /**
     * The second step of HotSpot's attach handshake. The listener's socket, {@code .java_pid<pid>} in the
     * temp directory, takes no connection, and no rename, unlink or hard link that would give it a name the
     * rule misses. The rule goes by name, not owner, so a JVM started inside the sandbox cannot be attached
     * to either.
     */
    private static final String MAC_DENY_JVM_ATTACH =
            "(deny network-outbound file-write* file-link (regex #\"/\\.java_pid[^/]*$\"))\n";

    /** The one socket outside a run's own folders that its commands need: macOS resolves names through it. */
    private static final String MAC_MDNS_SOCKET = "/private/var/run/mDNSResponder";

    private static final String MAC_DENY_UNIX_SOCKETS = "(deny network-outbound (remote unix-socket))\n";

    /**
     * Where a key-confined run's JVMs put their attach sockets on macOS. HotSpot binds {@code .java_pid<pid>} in
     * {@code confstr(_CS_DARWIN_USER_TEMP_DIR)}, and {@code jcmd} looks there, whatever {@code TMPDIR} says; libSystem
     * appends this variable's value to that folder (measured on macOS 27.2.1 with JDK 25), so every JVM the run starts
     * binds in a folder of the run's own, which Seatbelt can tell from the shared one by its path. libSystem appends it
     * to {@code _CS_DARWIN_USER_CACHE_DIR} and {@code _CS_DARWIN_USER_DIR} too, and a JVM's {@code java.io.tmpdir}
     * follows the temp folder (measured), so {@link #newAttachFolder} makes all three.
     */
    private static final String MAC_USER_DIR_SUFFIX_ENV = "DIRHELPER_USER_DIR_SUFFIX";

    /** The characters {@link #keyConfinedMacosProfile}'s regex rules can name a folder with, unescaped but the dot. */
    private static final Pattern MAC_ATTACH_FOLDER_CHARS = Pattern.compile("[A-Za-z0-9/._-]+");

    /** A name {@link #newAttachFolder} gives; a custom agent's temp folder, {@code jclaw-<8 hex digits>}, is not one. */
    private static final Pattern MAC_RUN_FOLDER_NAME = Pattern.compile("jclaw-[0-9a-f]{16}");

    private static final SecureRandom ATTACH_FOLDER_NAMES = new SecureRandom();

    private static final String GETCONF = "/usr/bin/getconf";

    /** Read once: macOS gives a user the same three folders for as long as the account exists. */
    private static volatile @Nullable MacUserFolders macUserFolders;

    /**
     * How long a run's folders stand unchanged before {@link #sweepAttachFolders} removes them: the age at which macOS's
     * own dirhelper job ({@code CLEAN_FILES_OLDER_THAN_DAYS=3} in {@code com.apple.bsd.dirhelper.plist}) removes what is
     * in the user's temp folder.
     */
    public static final Duration ATTACH_FOLDER_LIFETIME = Duration.ofDays(3);

    private static final Duration ATTACH_FOLDER_SWEEP_INTERVAL = Duration.ofHours(1);

    /** {@link System#nanoTime} from which the next sweep may start. */
    private static final AtomicLong NEXT_ATTACH_FOLDER_SWEEP = new AtomicLong(System.nanoTime());

    private static final AtomicReference<@Nullable List<String>> ATTACH_FOLDERS_MADE_FOR_TEST = new AtomicReference<>();

    /**
     * The temp folders a confined run may write to besides its write root. macOS shares them between every
     * program the user runs, their control sockets included.
     */
    private static final List<String> MAC_SHARED_TEMP = List.of("/private/tmp", "/private/var/folders");

    /**
     * LaunchServices starts an app outside the sandbox for whoever asks ({@code open}), which would run a
     * program the run wrote with none of this profile's rules.
     */
    private static final String MAC_DENY_LAUNCH_SERVICES = "(deny lsopen)\n";

    /**
     * The Main Agent's fence sends no Apple Event (the operator's ruling, JF-708). macOS already refuses a sandboxed
     * sender's event with {@code -10004}, but one that needs the operator's consent first waits on a prompt, whose Allow
     * would go to the responsible app, for code outside the fence to use later (inferred). With this rule each fails at
     * once with {@code -600}, while AppleScript that targets only itself still runs, and so does {@code open} where
     * {@link MainFence#launchServices} allows it, since LaunchServices sends its event (measured on 27.2.1).
     */
    private static final String MAC_DENY_APPLE_EVENTS = "(deny appleevent-send)\n";

    /** What {@link #fenceTmuxName} hashes for a fence that leaves LaunchServices open: Seatbelt's name for it. */
    private static final String LAUNCH_SERVICES_GRANT = "lsopen";

    /**
     * Where a script discards output: a shell's redirect and a Node child with {@code stdio: 'ignore'} open it for
     * writing and fail without this (JF-597). Data only, so the run changes nothing about the device itself.
     */
    private static final String MAC_ALLOW_DEV_NULL = "(allow file-write-data (literal \"/dev/null\"))\n";

    /** The setuid process viewers the Main Agent's fence runs outside the sandbox, where alone macOS starts them. */
    private static final List<String> MAC_SETUID_VIEWERS = List.of("/bin/ps", "/usr/bin/top");

    /**
     * What runs outside the Main Agent's fence while the operator lets its commands control apps (JF-1683). macOS refuses
     * a sandboxed sender's Apple Events whatever the profile allows, and a sandboxed {@code automator} runs no workflow
     * (measured on 27.3). {@code shortcuts} is here so a shortcut runs as it does from a terminal.
     */
    private static final List<String> MAC_AUTOMATION =
            List.of("/usr/bin/osascript", "/usr/bin/automator", "/usr/bin/shortcuts");

    /**
     * Where a tmux server and a screen session started outside the Main Agent's fence take a client's request to run
     * a command, which they run with none of the fence's limits (JF-697): tmux's default folder and GNU screen's
     * built-in one, anchored because root owns {@code /private/tmp} and the rule keeps each folder from moving, and
     * every folder named {@code .screen}, since macOS's screen keeps its named pipes in {@code $TMPDIR/.screen} and the
     * command may move {@code $TMPDIR}. No read, write, link or connection, so nothing in them takes a new name either
     * (measured: a hard link, a rename, a symlink, {@code /tmp}, a case variant and {@code /System/Volumes/Data} were
     * all refused).
     */
    private static final String MAC_SERVICE_FOLDER_OPS = "file-read* file-write* file-link network-outbound";

    private static final String MAC_SCREEN_FOLDERS = "(regex #\"^/private/tmp/screens(/|$)\") (regex #\"/\\.screen(/|$)\")";

    private static final String MAC_DENY_SAME_USER_SERVICES = "(deny " + MAC_SERVICE_FOLDER_OPS
            + " (regex #\"^/private/tmp/tmux-[0-9]+(/|$)\") " + MAC_SCREEN_FOLDERS + ")\n";

    /**
     * screen's folders alone, for a custom agent's run and one either key confines (JF-712): screen's named pipes are
     * files, which their socket rules miss, in a shared temp folder they may write, while tmux's server listens on a
     * socket, which those rules already refuse. A screen session cannot start inside any Seatbelt profile, so no run
     * has one of its own there to lose.
     */
    private static final String MAC_DENY_SCREEN_FOLDERS = "(deny " + MAC_SERVICE_FOLDER_OPS + " " + MAC_SCREEN_FOLDERS + ")\n";

    /** A path in any {@link #fenceTmuxFolder}, wherever a command has moved it, matched by name as {@code .screen} is. */
    private static final String MAC_ANY_FENCE_FOLDER = "(regex #\"/jclaw-fence-[^/]+(/|$)\")";

    /** A path in a {@link #fenceTmuxFolder} inside another, where a command can move a folder holding an earlier one. */
    private static final String MAC_FENCE_FOLDER_IN_FENCE_FOLDER = "(regex #\"/jclaw-fence-[^/]+/(.+/)?jclaw-fence-[^/]+(/|$)\")";

    /** How deep a {@link HarnessSandbox#fenceTmuxFolder} goes for tmux: {@code tmux-<uid>/<socket>} inside it. */
    private static final int FENCE_TMUX_FOLDER_DEPTH = 2;

    private static final String MAC_ENV = "/usr/bin/env";

    private static final String FENCE_TMUX_PREFIX = "jclaw-fence-";

    /**
     * A {@link #fenceTmuxFolder}'s name: JClaw's pid, then for a fence that may read more a suffix of 8 hex digits.
     * No longer, since a socket path holds at most 103 bytes on macOS and tmux's {@code tmux-<uid>/default} below
     * {@code jclaw-fence-<pid>-<suffix>} in the user's temp folder takes 100 with a pid of 5 digits, macOS's most.
     */
    private static final Pattern FENCE_TMUX_NAME = Pattern.compile(FENCE_TMUX_PREFIX + "(\\d{1,18})(-[0-9a-f]{8})?");

    /**
     * Where Linux services keep their control sockets: a container runtime's, the session and system D-Bus,
     * the systemd user instance. A confined run gets empty ones of its own: a custom agent's, and one under either key.
     * So does the Main Agent's fence when JClaw runs as root ({@link #mainFenceServiceMounts}).
     */
    private static final List<String> LINUX_RUNTIME_DIRS = List.of("/run", "/var/run");

    /**
     * systemd-logind's runtime folders, one per user: each holds its user's systemd manager and session bus, and by
     * the XDG spec every other per-user service's sockets.
     */
    private static final String LINUX_USER_RUNTIME = "/run/user";

    /**
     * Where screen keeps its sessions' sockets, as Debian, Ubuntu and Fedora build it. Run as a plain user, as it is
     * behind the fence where no setuid or setgid bit takes effect, screen refuses the folder unless all may write it.
     */
    private static final String LINUX_SCREEN_SOCKETS = "/run/screen";

    /**
     * Where a service running as JClaw's own user, root aside, listens for a client asking it to start a process.
     * tmux's is {@link #tmuxFolder}.
     */
    private static final List<String> LINUX_SAME_USER_SERVICE_DIRS = List.of(LINUX_USER_RUNTIME, LINUX_SCREEN_SOCKETS);

    private static final String LINUX_TMP = "/tmp";

    /**
     * Where an X server keeps its display sockets, in {@link #LINUX_TMP}. One that runs as the user, Xorg without root
     * or Xwayland, lets a client it admits type into the operator's terminal, which runs the command outside the fence.
     */
    private static final String X11_SOCKETS = ".X11-unix";

    private static final String XAUTHORITY_FILE = ".Xauthority";

    /**
     * Where libICE keeps the cookie an X session manager (gnome-session, ksmserver, xsm) admits a client by. Through
     * XSMP a client it admits registers a command, which the manager runs outside the fence once the client goes.
     */
    private static final String ICEAUTHORITY_FILE = ".ICEauthority";

    /** The variables that name the X display's cookie file and its session manager's, in that order. */
    private static final List<String> COOKIE_VARIABLES = List.of("XAUTHORITY", "ICEAUTHORITY");

    private static final String X_SERVER_AUTH = "-auth";

    /**
     * The shell {@link #withSignalFilter} starts bwrap through: its argv's first three entries, before the filter's
     * path and bwrap's own argv.
     */
    private static final List<String> SIGNAL_FILTER_SHELL = List.of("/bin/sh", "-c", "exec \"$@\" 9<\"$0\"");

    private static final Pattern PID = Pattern.compile("\\d{1,18}");

    /** The real, effective, saved and filesystem uid in a procfs {@code status}. */
    private static final Pattern STATUS_UIDS = Pattern.compile("^Uid:\\s+(\\d+)\\s+(\\d+)\\s+(\\d+)\\s+(\\d+)\\s*$",
            Pattern.MULTILINE);

    private static final long AT_NULL = 0;

    /** The auxv entry the kernel sets where a program started with privileges its starter lacked. */
    private static final long AT_SECURE = 23;

    /** A procfs {@code stat}'s start time, as an index into the fields after the process's name. */
    private static final int STAT_START_TIME = 19;

    private static final byte[] ELF_MAGIC = {0x7f, 'E', 'L', 'F'};

    /** The ELF header's byte that says whether the program's words are 32 (1) or 64 (2) bits. */
    private static final int ELF_CLASS = 4;

    private static final String UID_UNKNOWN = "JClaw's own uid cannot be read here, so the fence cannot find the folders"
            + " of the services that run as JClaw's user";

    private static final String RESOLV_CONF = "/etc/resolv.conf";

    /** Secret paths a coding run never needs to read (relative to $HOME). */
    private static final List<String> DENY_READ_HOME = List.of(
            ".ssh", ".aws", ".gnupg", ".config/gcloud", ".kube", ".netrc");

    /**
     * The probe {@link #bwrapLaunchFailure} runs: the smallest sandbox {@link #linuxArgv} builds on.
     * INSTALL.md's sandbox check gives operators this exact command, so its "ok" means JClaw's probe passes.
     */
    public static final List<String> BWRAP_PROBE = List.of(
            BWRAP, "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc", "--tmpfs", "/tmp", "true");

    /**
     * What a root bwrap needs and gets: its own user namespace, and no capabilities in it. A process that keeps
     * them could, with a full bounding set (a root JClaw outside Docker), unmount the tmpfs that hides $HOME
     * and the state folders.
     */
    private static final List<String> ROOT_FLAGS = List.of(UNSHARE_USER, "--cap-drop", "ALL");

    /**
     * {@link #BWRAP_PROBE} for a process running as root. Started as root, bwrap makes no user namespace of its
     * own and needs CAP_SYS_ADMIN for the mount namespace, which Docker drops; {@code --unshare-user} makes it
     * create one, which the container's seccomp profile allows, and {@code --cap-drop ALL} leaves the process
     * none of its capabilities. The container runs as root, so INSTALL.md
     * gives operators this command.
     */
    public static final List<String> BWRAP_PROBE_AS_ROOT = withUserNamespace(BWRAP_PROBE);

    private static final long UID = detectUid();

    private static final boolean RUNS_AS_ROOT = UID == 0;

    /** Whether this JVM runs as root, as a JClaw in its Docker image does. */
    public static boolean runsAsRoot() {
        return RUNS_AS_ROOT;
    }

    /** The user this JVM runs as, and so every process it starts; -1 where the host has no such number. */
    public static long uid() {
        return UID;
    }

    private static final int PROBE_LINE_LIMIT = 200;

    /** Only a success is kept: a host whose namespaces are fixed later is re-probed rather than refused for the JVM's life. */
    private static volatile boolean bwrapLaunched;

    /**
     * Whether this bwrap takes {@code --perms}, once {@link #mainFenceTakesPerms} has launched the fence's user
     * namespace here; as with {@link #bwrapLaunched}, a failure is probed again.
     */
    private static volatile @Nullable Boolean mainFencePerms;

    /** Whether bwrap has loaded a {@link MainFenceSignalFilter} here; as with {@link #bwrapLaunched}, a failure is probed again. */
    private static volatile boolean filterLoaded;

    /**
     * The two probes {@link #mainFenceTakesPerms} launches, and the one {@link #requireFilterLoads} does, or
     * null for the real one.
     */
    private record MainFenceProbes(List<String> withPerms, List<String> plain, @Nullable List<String> filtered) {}

    /**
     * Bound only by {@link #callWithMainFenceProbeForTest}: no host a test runs on can turn its user namespaces off,
     * nor run a bwrap older than {@code --perms}.
     */
    private static final ScopedValue<MainFenceProbes> MAIN_FENCE_PROBES_FOR_TEST = ScopedValue.newInstance();

    /**
     * Where {@link #displayCookies} looks: JClaw's environment, the user's home from the password database, and the scan
     * of the running processes, {@link SessionCookieScan#RUNNING} where null.
     */
    private record DisplayEnvironment(Map<String, String> variables, String userHome, @Nullable SessionCookieScan scan) {}

    /** Bound only by {@link #callWithDisplayEnvironmentForTest}, in place of JClaw's own. */
    private static final ScopedValue<DisplayEnvironment> DISPLAY_ENVIRONMENT_FOR_TEST = ScopedValue.newInstance();

    /**
     * Bound only by {@link #callWithSandboxProgramForTest}: what the readiness probes behind {@link #availability} launch
     * in place of {@code sandbox-exec} or {@code bwrap}.
     */
    private static final ScopedValue<Path> SANDBOX_PROGRAM_FOR_TEST = ScopedValue.newInstance();

    /** Which PID namespace a confined run gets here, once a launch has shown it; a failure is probed again. */
    private static volatile @Nullable LinuxPids confinedRunPids;

    private static final AtomicReference<CustomAgentOverride> CUSTOM_AGENT_OVERRIDE =
            new AtomicReference<>(CustomAgentOverride.NONE);

    private HarnessSandbox() {}

    private static List<String> withUserNamespace(List<String> bwrapCommand) {
        var out = new ArrayList<String>(bwrapCommand);
        out.addAll(1, ROOT_FLAGS);
        return List.copyOf(out);
    }

    /**
     * JClaw's uid, or -1 where {@code UnixSystem}, which reads it without touching a path, fails, as off Unix. The Linux
     * fence refuses to start on -1 ({@link #existingServiceFolders}).
     */
    private static long detectUid() {
        try {
            return new UnixSystem().getUid();
        } catch (LinkageError | RuntimeException _) {
            return -1;
        }
    }

    /**
     * The processes a bwrap run can signal. Linux has no rule for a signal's target, so a run that must reach
     * none outside it gets a PID namespace of its own: no process outside has a pid there, and {@code kill}
     * answers "No such process". Each run is its own namespace, so it does not reach what an earlier run of
     * the same agent left in the background either; {@code exec} stops that from outside
     * ({@code services.BackgroundProcesses}), where the namespace's processes have ordinary pids.
     *
     * <p>A PID namespace does not bound a process group. JClaw starts the run, so the run is born into
     * JClaw's group, and a signal to the caller's own group ({@code kill 0}) reaches every member of it,
     * whatever namespace each is in (measured). So a run in a PID namespace of its own is also in a session
     * of its own ({@code --new-session}), whose process groups hold only the run.
     */
    public enum LinuxPids {
        /**
         * JClaw's own namespace: the base argv, before a caller puts the run in one of its own, which only a test builds,
         * to pin its mounts. {@link LockedMountCheck} goes ahead of its command only where a lock binds something.
         */
        SHARED,
        /** A namespace of the run's own, with that namespace's procfs on {@code /proc}. */
        OWN,
        /**
         * A namespace of the run's own under the {@code /proc} the root bind brings. A container runtime mounts
         * over parts of {@code /proc}, and the kernel then refuses a new procfs to a user namespace (bwrap:
         * {@code Can't mount proc on /newroot/proc}). That {@code /proc} is read-only and lists the processes
         * outside by pids that mean nothing inside, so {@code ps} fails there and {@code pgrep} and
         * {@code pkill} match nothing of the run's own; a JVM, node and python3 start as usual (measured).
         */
        OWN_UNDER_OUTER_PROC
    }

    /** What a confined Linux run is kept from: the folders it sees empty, the network, and what a lock holds. */
    public record LinuxLimits(List<Path> hidden, boolean denyNetwork, boolean asRoot, List<String> ownRuntime, LinuxPids pids,
                              ProgramLock programs) {}

    /** JCLAW-709: how broadly the OS sandbox applies, from {@link #ACP_SANDBOX_KEY}. */
    public enum Scope {
        /** Never confine (shipped default). */
        OFF,
        /** Confine every acp run ({@code subagent.acp.sandbox=true}). */
        ALL,
        /** Confine only untrusted-origin runs ({@code subagent.acp.sandbox=untrusted}). */
        UNTRUSTED
    }

    /** Resolve {@link #ACP_SANDBOX_KEY}'s {@link Scope}. Unknown/empty/{@code false} → {@link Scope#OFF}. */
    public static Scope scope() {
        return scope(ACP_SANDBOX_KEY);
    }

    /** Resolve the {@link Scope} configured under {@code configKey}. Unknown/empty/{@code false} → {@link Scope#OFF}. */
    public static Scope scope(String configKey) {
        var raw = ConfigService.get(configKey, "").strip();
        if ("untrusted".equalsIgnoreCase(raw)) {
            return Scope.UNTRUSTED;
        }
        return Boolean.parseBoolean(raw) ? Scope.ALL : Scope.OFF;
    }

    /** True when the sandbox confines EVERY run ({@link Scope#ALL}) — the meaning
     *  a context-less caller of the 3-arg {@link #wrap} gets. */
    public static boolean enabled() {
        return scope() == Scope.ALL;
    }

    /**
     * JCLAW-1153: the origin trust of the tool call running on this thread, for native
     * tools that have no run id to resolve one from. Reuses the dangerous-tool gate's
     * verdict rather than defining "the operator" a second time — {@code untrusted} mode
     * must confine exactly the turns {@code tool.approval.offChannelPolicy} treats as
     * off-channel, or the two knobs disagree about the same turn. An unrecorded origin
     * classifies as untrusted, so a caller with no provenance is confined, not exempted.
     */
    public static boolean nativeToolTrustedOrigin() {
        return ChannelOriginTrust.isOperatorOrigin(
                DangerousActionGate.effectiveOrigin(ToolContext.conversationId()));
    }

    /** Whether {@link #wrap(List, File, List, String, boolean)} confines a run under {@code configKey} with this origin trust. */
    public static boolean confines(String configKey, boolean trustedOrigin) {
        return appliesTo(configKey, trustedOrigin);
    }

    /** Whether {@code configKey}'s {@link #scope(String)} confines a run with this origin trust. */
    private static boolean appliesTo(String configKey, boolean trustedOrigin) {
        return switch (scope(configKey)) {
            case OFF -> false;
            case ALL -> true;
            case UNTRUSTED -> !trustedOrigin;
        };
    }

    /**
     * Back-compat 3-arg wrap for callers with no origin-trust context: confines
     * only when the sandbox is on for EVERY run ({@link Scope#ALL}). The
     * untrusted-only mode ({@link Scope#UNTRUSTED}) needs an origin signal, so a
     * context-less caller is treated as trusted (unconfined) under it.
     */
    public static List<String> wrap(List<String> argv, File session, HarnessAdapter adapter) {
        return wrap(argv, session, adapter, true);
    }

    /**
     * Wrap {@code argv} in the platform sandbox, confining writes to
     * {@code session} plus the adapter's declared allowances. No-op passthrough
     * when the sandbox does not apply to this run (see {@link Scope} and
     * {@code trustedOrigin}). Throws {@link SandboxUnavailableException} when the
     * sandbox applies but this platform is unsupported or the sandbox binary is
     * absent — the caller must treat that as fail-closed (abort the run).
     *
     * @param trustedOrigin JCLAW-709: whether the run originates from the trusted
     *                       operator (web chat or voice mode). Ignored unless the
     *                       configured {@link Scope} is {@link Scope#UNTRUSTED},
     *                       where only {@code false} (untrusted origin) confines.
     */
    public static List<String> wrap(List<String> argv, @Nullable File session, HarnessAdapter adapter,
                                    boolean trustedOrigin) {
        return wrap(argv, session, adapter.sandboxAllowances(), ACP_SANDBOX_KEY, trustedOrigin);
    }

    /**
     * The folder a coding run works in.
     *
     * @param dir   its path with the links on the way followed already, which need not exist
     * @param named its path before any link in it was followed
     * @param own   the workspace of the run's agent ({@link WorkspaceFiles#workspacePathAsNamed}), or null where the run has
     *              no agent: every workspace is another's then
     */
    public record RunFolder(File dir, Path named, @Nullable Path own) {}

    /** {@link #wrap(List, File, HarnessAdapter, boolean)} for a run whose folder may have been reached through a link. */
    public static List<String> wrapCodingRun(List<String> argv, RunFolder session, HarnessAdapter adapter,
                                             boolean trustedOrigin) {
        return wrap(argv, session, adapter.sandboxAllowances(), ACP_SANDBOX_KEY, trustedOrigin, ProgramLock.NONE);
    }

    /**
     * JCLAW-1153: wrap {@code argv} for a caller that has no {@link HarnessAdapter} —
     * a native tool that spawns a process. Identical to the adapter overload except
     * that the extra write grants come from {@code allowances} directly, the
     * tri-state is read from {@code configKey}, and under {@link #SHELL_SANDBOX_KEY}
     * {@link #SHELL_NETWORK_KEY} can cut the network.
     *
     * @param writeRoot   the one directory the process may write to (plus the
     *                    profile's fixed temp/dev grants). For a shell run this is
     *                    the agent's resolved workspace root.
     * @param allowances  extra paths to grant, absolute or {@code $HOME}-relative,
     *                    the way {@link HarnessAdapter#sandboxAllowances} declares
     *                    a harness's own state.
     */
    public static List<String> wrap(List<String> argv, @Nullable File writeRoot, List<String> allowances,
                                    String configKey, boolean trustedOrigin) {
        return wrap(argv, writeRoot, allowances, configKey, trustedOrigin, ProgramLock.NONE);
    }

    private static List<String> wrap(List<String> argv, @Nullable File writeRoot, List<String> allowances,
                                     String configKey, boolean trustedOrigin, ProgramLock programs) {
        return wrap(argv, writeRoot == null ? null : new RunFolder(writeRoot, writeRoot.toPath(), null), allowances, configKey,
                trustedOrigin, programs);
    }

    private static List<String> wrap(List<String> argv, @Nullable RunFolder run, List<String> allowances, String configKey,
                                     boolean trustedOrigin, ProgramLock programs) {
        if (!appliesTo(configKey, trustedOrigin)) return argv;
        if (run == null) {
            throw new SandboxUnavailableException(
                    "sandboxing requires a session working directory, but none was resolved");
        }
        var named = run.named();
        var resolved = Allowances.of(allowances, System.getProperty("user.home", ""));
        var root = Allowance.writeRoot(run.dir(), named, resolved.home());
        if (configKey.equals(ACP_SANDBOX_KEY)) {
            // First: where a secret is itself a link, linkedFolderRejection's advice to replace the link would be wrong.
            refuseFolderOfHomeSecret(root.real(), named);
            var hidden = SandboxHiddenRoots.confined();
            var linked = resolved.linkedFolderRejection(root, named, hidden);
            if (linked == null) linked = linkedWorkspaceRejection(root, named, run.own());
            if (linked == null) linked = resolved.linkedStateRejection(root, hidden);
            if (linked != null) throw new SandboxUnavailableException(linked);
            refuseFolderOfJclawsOwn(root.real(), named);
            return inPlatformSandbox(argv, root, resolved, configKey, withWriteRootInPlace(root, programs));
        }
        return inPlatformSandbox(argv, root, resolved, configKey, programs);
    }

    /** {@code argv} in this platform's sandbox, with {@code root} as it was resolved for the check that let it start. */
    private static List<String> inPlatformSandbox(List<String> argv, Allowance root, Allowances resolved, String configKey,
                                                  ProgramLock programs) {
        if (onMac()) {
            requireBinary(SANDBOX_EXEC, configKey);
            return macos(argv, root, resolved, configKey, programs);
        }
        if (onLinux()) {
            requireBinary(BWRAP, configKey);
            var limits = keyConfinedLimits(configKey, linuxOwnRuntimeHere(SubprocessEnv.filteredHostEnv().get("PATH")),
                    confinedRunPids(), programs);
            return amongItsMounts(keyConfinedLinuxArgv(argv, root, resolved.withTrustFolder(), limits), root.real(),
                    limits.hidden());
        }
        throw noSandboxHere(configKey);
    }

    private static SandboxUnavailableException noSandboxHere(String configKey) {
        return new SandboxUnavailableException(
                ("%s is enabled but this platform (%s) has no supported sandbox "
                        + "— native Windows needs AppContainer/Job Objects (unimplemented); on Windows "
                        + "run JClaw under WSL2. Disable the sandbox or move to a supported host.")
                        .formatted(configKey, System.getProperty("os.name")));
    }

    /**
     * Wrap a custom agent's {@code exec} run: confined whatever {@link #SHELL_SANDBOX_KEY} says, with
     * writes limited to {@code writeRoot} and the network cut under {@link #SHELL_NETWORK_KEY}{@code =deny}.
     * On macOS the profile is {@link #customAgentMacosProfile}; on Linux it is {@link #linuxArgv}, which
     * already hides {@code $HOME}, {@link #inOwnUserNamespace in a user namespace of its own}, with
     * {@link #linuxOwnRuntime runtime folders of its own} and in a
     * {@link LinuxPids PID namespace and session of its own}.
     *
     * @param writeRoot   the agent's workspace with every link on the way to it followed
     * @param environment the command's whole environment, which on Linux bwrap gets only in part
     *                    ({@link #withStartVariablesInside})
     * @throws WorkspaceReplacedException where a link has taken the place of {@code writeRoot}
     * @throws SandboxUnavailableException with the bare reason when no sandbox can start here
     */
    public static ConfinedShell wrapCustomAgentShell(List<String> argv, File writeRoot, Map<String, String> environment) {
        return wrapCustomAgentShell(argv, writeRoot, environment, ProgramLock.NONE, List.of());
    }

    /**
     * {@link #wrapCustomAgentShell(List, File, Map)} with {@code programs} locked against the command (JF-791): on macOS
     * every path, as the fence locks it; on Linux those inside the write root ({@link #confinedLinuxLock}), each folder
     * it pins there made first ({@link #makeMissingPinnedFolders}). {@code folders} are open to it as well (JF-1684).
     */
    public static ConfinedShell wrapCustomAgentShell(List<String> argv, File writeRoot, Map<String, String> environment,
                                                     ProgramLock programs, List<AgentFolders.Folder> folders) {
        var override = Objects.requireNonNull(CUSTOM_AGENT_OVERRIDE.get());
        if (override == CustomAgentOverride.PASSTHROUGH) return new ConfinedShell(argv, Map.copyOf(environment));
        if (override.unavailableReason() != null) throw new SandboxUnavailableException(override.unavailableReason());
        var ready = availability();
        if (!ready.available()) throw new SandboxUnavailableException(ready.reason());
        var home = System.getProperty("user.home", "");
        var extraReads = extraHomeReads(home);
        var pathEnv = SubprocessEnv.filteredHostEnv().get("PATH");
        var hidden = customAgentHiddenRoots();
        var root = followedWorkspace(writeRoot);
        if (ready.mechanism().equals(BWRAP)) {
            var allowances = Allowances.of(extraReads, home).withBuiltInSkills(root.real()).withTrustFolder()
                    .withFolders(folders);
            var present = linuxHiddenRoots(ownSecretFolders(), hidden);
            makeMissingPinnedFolders(confinedLinuxLock(programs, root, allowances, present));
            var inside = withStartVariablesInside(argv, environment, SubprocessEnv.filteredHostEnv());
            return new ConfinedShell(customAgentLinuxArgv(inside.argv(), root, allowances,
                    new LinuxLimits(present, deniesNetwork(SHELL_SANDBOX_KEY), RUNS_AS_ROOT, linuxOwnRuntimeHere(pathEnv),
                            confinedRunPids(), programs)), inside.environment());
        }
        if (home.isBlank()) throw new SandboxUnavailableException("the home folder (user.home) is not set");
        var temp = customAgentTempDir(writeRoot);
        var profile = customAgentMacosProfile(root, Allowances.of(List.of(), home).withFolders(folders), hidden,
                deniesNetwork(SHELL_SANDBOX_KEY), homeReadReopens(pathEnv, home, extraReads), plainFolderRealPath(temp),
                programs);
        var out = new ArrayList<String>(List.of(SANDBOX_EXEC, "-p",
                profile + macTrustFolderReadOnly() + macOwnLinksStayInPlace()));
        out.addAll(argv);
        var started = new LinkedHashMap<>(environment);
        // After the command's own, so a TMPDIR the model passes cannot point the run's tools back at the shared folder.
        started.put("TMPDIR", temp.toString());
        return new ConfinedShell(List.copyOf(out), Collections.unmodifiableMap(started));
    }

    /**
     * Wrap the Main Agent's {@code exec} run under {@link #SHELL_SANDBOX_KEY} as
     * {@link #wrap(List, File, List, String, boolean)} does, with no allowance. Only bwrap needs the command's loader
     * variables set inside: {@code sandbox-exec} is a platform binary, into which dyld loads no {@code DYLD_} library
     * (measured on macOS 27.2.1, JF-707).
     *
     * @param writeRoot   the agent's workspace with every link on the way to it followed
     * @param environment the command's whole environment, which on Linux bwrap gets only in part
     *                    ({@link #withStartVariablesInside})
     * @throws WorkspaceReplacedException when the key confines this run and a link has taken the place of
     *                                    {@code writeRoot}
     * @throws SandboxUnavailableException when the key confines this run and no sandbox can start here
     */
    public static ConfinedShell wrapKeyConfinedShell(List<String> argv, File writeRoot, boolean trustedOrigin,
                                                     Map<String, String> environment) {
        return wrapKeyConfinedShell(argv, writeRoot, trustedOrigin, environment, ProgramLock.NONE);
    }

    /**
     * {@link #wrapKeyConfinedShell(List, File, boolean, Map)} with {@code programs} locked against the command as
     * {@link #wrapCustomAgentShell(List, File, Map, ProgramLock, List)} locks them (JF-791).
     */
    public static ConfinedShell wrapKeyConfinedShell(List<String> argv, File writeRoot, boolean trustedOrigin,
                                                     Map<String, String> environment, ProgramLock programs) {
        if (!appliesTo(SHELL_SANDBOX_KEY, trustedOrigin)) return new ConfinedShell(argv, Map.copyOf(environment));
        var root = followedWorkspace(writeRoot);
        var inside = onLinux() ? withStartVariablesInside(argv, environment, SubprocessEnv.filteredHostEnv())
                : new FencedStart(argv, Map.copyOf(environment));
        var resolved = Allowances.of(List.of(), System.getProperty("user.home", ""));
        return new ConfinedShell(inPlatformSandbox(inside.argv(), root, resolved, SHELL_SANDBOX_KEY,
                withWriteRootInPlace(root, programs)), inside.environment());
    }

    /**
     * {@code programs}, with what keeps {@code root} where it is, since the next run must open the same folder. On Linux it
     * is a mount point, which the kernel neither renames nor removes; on macOS the write grant covers the folder's own name
     * too, so it takes rules of its own.
     */
    private static ProgramLock withWriteRootInPlace(Allowance root, ProgramLock programs) {
        return onMac() ? programs.pinning(withFoldersAbove(List.of(root.real()))) : programs;
    }

    /**
     * Refuses an agent's shell where a link at {@code named}, its workspace, leads into a folder hidden from it or into
     * another agent's workspace, or to a folder that holds either or a link on the way to such a workspace. {@code workspace}
     * is that path with the link followed, as the wraps are given it.
     *
     * @throws LinkedWorkspaceException naming the link, where it leads and what to change
     */
    public static void refuseLinkedWorkspace(File workspace, Path named, boolean customAgent) {
        var root = Allowance.writeRoot(workspace, named, System.getProperty("user.home", ""));
        // The hidden folders and the agents' names cost most of the check, and hardly any workspace is a link.
        if (!root.linked()) return;
        var where = linkedWhereClosed(root, named, "its shell",
                customAgent ? customAgentHiddenRoots() : SandboxHiddenRoots.confined(), true);
        if (where != null) throw new LinkedWorkspaceException(where);
    }

    /**
     * Why JClaw opens no file in {@code workspace} for the agent, or null: {@link #refuseLinkedWorkspace} would refuse its
     * shell there (JF-1568). Where {@code shell.sandbox} does not confine the Main Agent, its shell may write in every
     * agent's workspace, so its files are refused only at JClaw's secret folders, a backup folder in the workspaces among
     * them. {@code untrusted} counts as on, whoever asks: a guest's download, prompt or queued job is JClaw's own work
     * outside a tool call, where no origin says for whom it is.
     *
     * @param workspace that path with the link followed
     * @param named     {@link WorkspaceFiles#workspacePathAsNamed}
     */
    public static @Nullable String workspaceFilesRejection(Path workspace, Path named) {
        var root = Allowance.writeRoot(workspace.toFile(), named, System.getProperty("user.home", ""));
        if (!root.linked()) return null;
        String where;
        if (!WorkspaceFiles.isMainAgents(named)) {
            where = linkedWhereClosed(root, named, "the agent", customAgentHiddenRoots(), true);
        } else if (scope(SHELL_SANDBOX_KEY) != Scope.OFF) {
            where = linkedWhereClosed(root, named, "the agent", SandboxHiddenRoots.confined(), true);
        } else {
            where = linkedWhereClosed(root, named, "the agent", SandboxHiddenRoots.secrets(), false);
        }
        return where == null ? null : where + REPLACE_THE_LINK;
    }

    /**
     * Where {@code root}, a workspace a link at {@code named} leads to, is closed to {@code reader}, for a refusal, or null:
     * in a folder of {@code hidden}, around one, or, for {@code othersToo}, at another agent's workspace.
     */
    private static @Nullable String linkedWhereClosed(Allowance root, Path named, String reader, List<Path> hidden,
                                                      boolean othersToo) {
        var allowances = Allowances.of(List.of(), System.getProperty("user.home", ""));
        var entered = allowances.hiddenFolderEntered(root, named, hidden);
        if (entered != null) {
            return "%s, the agent's workspace, leads through a link into %s, which %s may not read"
                    .formatted(named, entered, reader);
        }
        var held = allowances.hiddenFolderHeld(root, hidden);
        if (held != null) {
            return "%s, the agent's workspace, leads through a link to %s, and %s may not read %s in it"
                    .formatted(named, root.real(), reader, held);
        }
        var other = othersToo ? otherAgentsWorkspace(root.real(), named) : null;
        return other == null ? null : "%s, the agent's workspace, leads through a link %s"
                .formatted(named, whereToOthers(root.real(), other));
    }

    /** How a refusal says where a link leads: {@code real}, for which {@link #otherAgentsWorkspace} gave {@code other}. */
    private static String whereToOthers(Path real, WorkspaceFiles.AgentWorkspace other) {
        if (isIn(real, other.folder())) return "into %s, the workspace of the agent %s".formatted(other.folder(), other.agent());
        return (isIn(other.folder(), real) ? "to %s, which holds %s, the workspace of the agent %s"
                : "to %s, where %s, the workspace of the agent %s, could be replaced")
                .formatted(real, other.folder(), other.agent());
    }

    /**
     * The workspace of an agent other than the one whose own is named {@code own}, where {@code folder}, a real path, is
     * that workspace, lies in it, holds it or is on the way there ({@link Way#heldBy}), or null (JF-1569, JF-1567). It looks
     * every agent up, so ask it only where a link leads to {@code folder}.
     *
     * @param own {@link WorkspaceFiles#workspacePathAsNamed}, for a subagent its root's, or null for no agent
     */
    public static WorkspaceFiles.@Nullable AgentWorkspace otherAgentsWorkspace(Path folder, @Nullable Path own) {
        var all = SandboxHiddenRoots.canonical(WorkspaceFiles.workspaceRoot());
        var holdsAll = isIn(all, folder);
        return WorkspaceFiles.workspacesOfOthers(own).stream().map(other -> LinkedPlace.of(other, all))
                .filter(other -> strictlyBelow(other.end(), all))
                .filter(other -> holdsAll || isIn(folder, other.end(), all)
                        || Stream.concat(Stream.of(other.end()), other.steps().stream()).anyMatch(p -> isIn(p, folder, all)))
                .findFirst().map(other -> new WorkspaceFiles.AgentWorkspace(other.agent(), other.end())).orElse(null);
    }

    /**
     * Where {@code agent}'s workspace is: the folder at its name, or the {@code end} of a link there, by the
     * {@link Way#steps}. Nothing need be made at that end yet, since whoever makes the folder makes the agent's workspace.
     */
    private record LinkedPlace(String agent, List<Path> steps, Path end) {

        static LinkedPlace of(WorkspaceFiles.AgentWorkspace other, Path all) {
            var named = all.resolve(other.agent());
            // Asked first: following the path looks at each folder on it, and hardly any workspace is a link.
            if (!Files.isSymbolicLink(named)) return new LinkedPlace(other.agent(), List.of(), other.folder());
            var way = Way.to(named);
            return new LinkedPlace(other.agent(), way.steps().toList(), SandboxHiddenRoots.canonical(way.real()));
        }
    }

    /**
     * Why a confined coding run of the agent whose workspace is {@code own} is refused {@code folder}, or null: a link in
     * {@code named} leads it to another agent's workspace, to its own as a whole, to a folder beside the agents' own, or, for
     * a custom agent's run, to a built-in skill of its own that only the Main Agent may change (JF-1567).
     */
    private static @Nullable String linkedWorkspaceRejection(Allowance folder, Path named, @Nullable Path own) {
        if (!folder.linked()) return null;
        var real = folder.real();
        // The agent's own files stay its own where another agent's workspace is a link to them. By name, since no link is
        // left in the real path: it goes through no workspace that is itself a link.
        var inOwn = own != null && strictlyBelow(real, SandboxHiddenRoots.spelled(own));
        var where = inOwn ? null : amongWorkspaces(real, own);
        if (where == null && own != null) where = atOwnBuiltInSkill(real, own);
        return where == null ? null : ("sandbox: %s, the folder the coding run would work in, leads through a link %s. Replace"
                + " the link with a real folder, and start the run again").formatted(named, where);
    }

    /**
     * Where {@code real}, which is no folder in the workspace {@code own}, is among the workspaces, for a refusal, or null
     * where a link may lead a run there.
     */
    private static @Nullable String amongWorkspaces(Path real, @Nullable Path own) {
        var all = SandboxHiddenRoots.canonical(WorkspaceFiles.workspaceRoot());
        if (isIn(all, real)) return "to %s, which holds the agents' workspaces".formatted(real);
        var other = otherAgentsWorkspace(real, own);
        if (other != null) return whereToOthers(real, other);
        var workspace = own == null ? null : Way.to(own);
        if (workspace != null && workspace.heldBy(real) != null) {
            return isSame(workspace.real(), real) ? "to %s, the agent's own workspace".formatted(real)
                    : "to %s, where the run could replace %s, the agent's own workspace".formatted(real, workspace.real());
        }
        // A new agent takes the folder of its name there with all it holds.
        return isSame(all, Objects.requireNonNull(real.getParent()))
                ? "to %s, which lies beside the agents' workspaces in %s".formatted(real, all) : null;
    }

    /**
     * Where {@code real} is, for a refusal, if it is the agent's copy of a built-in skill, which the agent may only read, a
     * folder in one, or a folder that holds one or a link on the way to it. Where the agent has no copy, only a folder at
     * that name or in it is refused. Null otherwise, a {@code skills/} that holds no copy included.
     */
    private static @Nullable String atOwnBuiltInSkill(Path real, Path own) {
        if (WorkspaceFiles.isMainAgents(own)) return null;
        var workspace = SandboxHiddenRoots.canonical(own);
        var skills = workspace.resolve("skills");
        // The file tools take the names in any letter case, on Linux too, where isIn tells the cases apart.
        var byName = Stream.iterate(real, Objects::nonNull, Path::getParent)
                .filter(p -> p.getNameCount() == skills.getNameCount() + 1 && WorkspacePathGuard.isInBuiltInSkill(workspace, p));
        var copies = BuiltInSkills.NAMES.stream().map(skills::resolve);
        return Stream.concat(byName, copies).map(Way::to)
                .filter(skill -> isIn(real, skill.real()) || Files.isDirectory(skill.real()) && skill.heldBy(real) != null)
                .findFirst()
                .map(skill -> "to %s, where the run could change %s%s, a built-in skill that the agent may only read"
                        .formatted(real, skill.written(),
                                skill.links().isEmpty() ? "" : ", which leads to %s".formatted(skill.real())))
                .orElse(null);
    }

    /**
     * {@code workspace} as the folder a shell opens. Its caller followed every link on the way there and had the result
     * judged, so a link found now was put there since and leads wherever that program chose: none is followed.
     */
    private static Allowance followedWorkspace(File workspace) {
        var root = Allowance.writeRoot(workspace);
        // A link that leads nowhere resolves to its own path, so linked() misses it.
        if (root.linked() || Files.isSymbolicLink(workspace.toPath())) throw new WorkspaceReplacedException(workspace);
        return root;
    }

    /**
     * A run as {@link #wrapCustomAgentShell} or {@link #wrapKeyConfinedShell} confines it: the argv to start, and the
     * whole environment to start it with, which is not the command's own where bwrap starts it (JF-707).
     */
    public record ConfinedShell(List<String> argv, Map<String, String> env) {}

    /**
     * Refuses the coding run {@link #wrapCodingRun} would refuse in {@code session}, for where that folder or its harness's
     * {@code state} leads or because no sandbox can start here. For a caller to ask before it makes the folder, which would
     * otherwise be made wherever a link led (JF-1545).
     *
     * @throws SandboxUnavailableException with the reason the run would end with
     */
    public static void refuseBeforeFolderIsMade(RunFolder session, List<String> state) {
        var named = session.named();
        var resolved = Allowances.of(state, System.getProperty("user.home", ""));
        var folder = Allowance.writeRoot(session.dir(), named, resolved.home());
        refuseFolderOfHomeSecret(folder.real(), named);
        var hidden = SandboxHiddenRoots.confined();
        var linked = resolved.linkedFolderRejection(folder, named, hidden);
        if (linked == null) linked = linkedWorkspaceRejection(folder, named, session.own());
        if (linked == null) linked = resolved.linkedStateRejection(folder, hidden);
        if (linked != null) throw new SandboxUnavailableException(linked);
        refuseFolderOfJclawsOwn(folder.real(), named);
        // Not sandbox-exec, which every Mac has and whose lookup starts a process each time; a bwrap that started is kept.
        if (onLinux()) requireBinary(BWRAP, ACP_SANDBOX_KEY);
        else if (!onMac()) throw noSandboxHere(ACP_SANDBOX_KEY);
    }

    /**
     * {@link #refuseBeforeFolderIsMade} for a run {@link #wrapCodingRunFence} takes, whose harness could write nothing in a
     * folder the fence keeps read-only (JF-1744).
     *
     * @throws SandboxUnavailableException with the reason the run would end with
     */
    public static void refuseFolderTheFenceCloses(Path folder, File workspaceRoot) {
        var rejection = MainFence.codingRun(workspaceRoot).runFolderRejection(SandboxHiddenRoots.canonical(folder));
        if (rejection != null) throw new SandboxUnavailableException(rejection);
    }

    static boolean onMac() {
        var os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("mac") || os.contains("darwin");
    }

    private static boolean onLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    /** The macOS half of {@link Allowances#withTrustFolder}: a last rule, so no temp-folder write grant outranks it. */
    private static String macTrustFolderReadOnly() {
        var trust = SecretProxy.trustFolder();
        return trust == null ? "" : rule("deny", "file-write*", SandboxHiddenRoots.canonical(trust).toString());
    }

    /**
     * What the Main Agent's fence protects (JF-325), as canonical paths, the form Seatbelt and bwrap match.
     *
     * @param readOnly the checkout, the Play framework, the Gradle cache a restart loads its jars from, the
     *                 secrets proxy's trust folder, JClaw's Java while it runs from beside the install
     *                 ({@link JavaRuntimeService#besideInstall}) and a backup folder kept outside all of these, readable
     *                 and never writable
     * @param writable the agents' workspaces, writable inside the read-only checkout
     * @param hidden   JClaw's secret folders, neither readable nor writable:
     *                 {@link SandboxHiddenRoots#secretsButBackups()}, without {@code logs/} for the Main Agent
     * @param readable paths inside a hidden one that stay readable, never writable: a backup folder kept there, which
     *                 the operator's backup task uploads (JF-325), and for a stdio MCP server the files the operator
     *                 lists for it (JF-396)
     * @param jvmPid   JClaw's own process, whose memory holds what {@code hidden} keeps off disk: the fenced shell
     *                 attaches to any JVM but this one
     * @param launchServices whether LaunchServices stays open on macOS, so the process can open an app, a file or a
     *                 link, for a stdio MCP server the operator lets open apps (JF-718); an app it opens runs outside
     *                 the fence
     * @param programs what a loosened stdio MCP server's start runs, locked against the process (JF-731)
     * @param ownFolders folders inside a hidden one the process alone reads and writes: for a loosened stdio MCP server
     *                 behind the fence, its own runner files (JF-731)
     * @param openAsRoot where JClaw runs as root in a container, the folders that stay as they are while the rest of the
     *                 disk is read-only ({@link #openBesideSystem}, JF-1664); empty where the whole disk stays as it is
     */
    public record MainFence(List<Path> readOnly, Path writable, List<Path> hidden, List<Path> readable, long jvmPid,
                            boolean launchServices, ProgramLock programs, List<Path> ownFolders, List<Path> openAsRoot) {

        /** The folders directly in {@code /} that hold the system. On most systems some are links into {@code /usr}. */
        private static final Set<String> SYSTEM_FOLDERS = Set.of("bin", "boot", "etc", "lib", "lib32", "lib64", "libx32",
                "opt", "sbin", "usr", "var");

        /** The fence with LaunchServices closed and no program locked. */
        public MainFence(List<Path> readOnly, Path writable, List<Path> hidden, List<Path> readable, long jvmPid) {
            this(readOnly, writable, hidden, readable, jvmPid, false);
        }

        /** The fence with no program locked. */
        public MainFence(List<Path> readOnly, Path writable, List<Path> hidden, List<Path> readable, long jvmPid,
                         boolean launchServices) {
            this(readOnly, writable, hidden, readable, jvmPid, launchServices, ProgramLock.NONE, List.of(), List.of());
        }

        /** The fence for this install, around the workspaces under {@code workspaceRoot}. */
        public static MainFence current(File workspaceRoot) {
            var readOnly = new ArrayList<>(OwnFolders.program());
            var trust = SecretProxy.trustFolder();
            if (trust != null) readOnly.add(SandboxHiddenRoots.canonical(trust));
            var java = JavaRuntimeService.besideInstall();
            if (java != null) readOnly.add(java);
            var writable = SandboxHiddenRoots.canonical(workspaceRoot.toPath());
            var hidden = SandboxHiddenRoots.secretsButBackups();
            var backups = SandboxHiddenRoots.canonical(DatabaseService.backupsDir());
            var reopened = SandboxHiddenRoots.backupsNamedInASecretFolder()
                    && SandboxHiddenRoots.beneath(backups, hidden) != null;
            if (!beneathOrAt(backups, hidden) && !beneathOrAt(backups, readOnly) && !backups.startsWith(writable)
                    && !holdsWhatIsInUse(backups, readOnly, writable, hidden)) {
                readOnly.add(backups);
            }
            var fence = new MainFence(List.copyOf(readOnly), writable, hidden, reopened ? List.of(backups) : List.of(),
                    ProcessHandle.current().pid());
            return keepsSystem(RUNS_AS_ROOT, onLinux(), UpgradeService.isContainer()) ? fence.keepingSystem() : fence;
        }

        /**
         * {@link #current} for the Main Agent's own commands and file tool, which read {@code logs/} and change nothing in it
         * (the operator's ruling of 2026-12-30, JF-1767). A stdio MCP server runs other people's code, so its fence hides it.
         * A {@code logs/} that leads into a folder still closed, or to one the fence cannot make read-only, stays hidden.
         */
        public static MainFence mainAgent(File workspaceRoot) {
            var fence = current(workspaceRoot);
            var closed = SandboxHiddenRoots.closedToMainAgent();
            var logs = SandboxHiddenRoots.logs().stream().filter(p -> !beneathOrAt(p, closed)
                    && !p.startsWith(fence.writable()) && !holdsWhatIsInUse(p, fence.readOnly(), fence.writable(), closed))
                    .toList();
            var readOnly = Stream.concat(fence.readOnly().stream(),
                    logs.stream().filter(p -> !beneathOrAt(p, fence.readOnly()))).toList();
            return new MainFence(readOnly, fence.writable(),
                    fence.hidden().stream().filter(p -> !logs.contains(p)).toList(), fence.readable(), fence.jvmPid(),
                    fence.launchServices(), fence.programs(), fence.ownFolders(), fence.openAsRoot());
        }

        /**
         * Whether the fences keep the system's folders read-only: as root in a container alone (JF-1744). Its operator wants a
         * container nothing changes, and on a machine of their own one may want JClaw to install packages. Any other user
         * cannot write there anyway.
         */
        public static boolean keepsSystem(boolean root, boolean linux, boolean container) {
            return root && linux && container;
        }

        private MainFence keepingSystem() {
            return withOpenAsRoot(openBesideSystem(SandboxHiddenRoots.canonical("/"), List.of("/var/tmp",
                    System.getProperty("user.home", ""), System.getProperty("java.io.tmpdir", ""))));
        }

        /**
         * The folders a command behind the fence may still write as root in a container (JF-1664): each folder directly in
         * {@code top}, {@code /}, but the {@link #SYSTEM_FOLDERS}, so one the operator mounted there stays open, and each of
         * {@code needed} inside a system one. Everything else is read-only, {@code top} itself included: {@code /bin} and
         * {@code /lib} are links in it on most systems, and a command that pointed one elsewhere chose the {@code sh} and the
         * loader of whatever root starts next. Public so a test can pin it.
         *
         * @throws SandboxUnavailableException where {@code top} cannot be listed
         */
        public static List<Path> openBesideSystem(Path top, List<String> needed) {
            try (var entries = Files.list(top)) {
                var open = entries.filter(p -> !SYSTEM_FOLDERS.contains(p.getFileName().toString())
                        && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).sorted().toList();
                // Below a system folder only: one that is a system folder, or holds one, would open that whole.
                var within = needed.stream().filter(p -> p.startsWith("/")).map(SandboxHiddenRoots::canonical)
                        .filter(p -> p.getNameCount() > top.getNameCount() + 1 && p.startsWith(top) && Files.isDirectory(p)
                                && !beneathOrAt(p, open)).distinct().sorted();
                return Stream.concat(open.stream(), within).toList();
            } catch (IOException e) {
                throw new SandboxUnavailableException("the fence cannot list %s: %s".formatted(top, e));
            }
        }

        /** Whether {@code path}, canonical, is part of the system this fence keeps read-only as root ({@link #openAsRoot}). */
        public boolean keepsAsSystem(Path path) {
            return !openAsRoot.isEmpty() && !beneathOrAt(path, openAsRoot) && !path.startsWith(writable);
        }

        /** This fence with all but {@code folders} read-only on Linux ({@link #openAsRoot}). */
        public MainFence withOpenAsRoot(List<Path> folders) {
            return new MainFence(readOnly, writable, hidden, readable, jvmPid, launchServices, programs, ownFolders,
                    List.copyOf(folders));
        }

        /**
         * Whether {@code folder} holds one of the fence's own folders, the home folder or the temp folder, so that read-only
         * it would stop work the fence leaves alone.
         */
        private static boolean holdsWhatIsInUse(Path folder, List<Path> readOnly, Path writable, List<Path> hidden) {
            var home = SandboxHiddenRoots.canonical(System.getProperty("user.home", ""));
            var temp = SandboxHiddenRoots.canonical(System.getProperty("java.io.tmpdir", ""));
            return Stream.of(readOnly, hidden, List.of(writable, home, temp)).flatMap(List::stream)
                    .anyMatch(p -> p.startsWith(folder));
        }

        /**
         * The fence of a coding run {@link #ACP_SANDBOX_KEY} leaves unconfined (JF-1241): it reads and writes all but
         * JClaw's secret folders, the backup folder among them, so it can work on JClaw's code as a developer's session
         * does, with a worktree under {@code .claude/worktrees/}, commits and builds. The secrets proxy's trust folder
         * alone stays read-only, and in a container the system and JClaw's program too (JF-1744).
         */
        public static MainFence codingRun(File workspaceRoot) {
            return codingRun(workspaceRoot, keepsSystem(RUNS_AS_ROOT, onLinux(), UpgradeService.isContainer()));
        }

        /**
         * {@link #codingRun(File)} in a container or not, public so a test can pin it on any host. A source checkout stays
         * writable in a container too, since a run there works on JClaw's code.
         */
        public static MainFence codingRun(File workspaceRoot, boolean keepsSystem) {
            var readOnly = new ArrayList<Path>();
            // By its real path: a command that could replace a link to it would choose the answer.
            var program = OwnFolders.real(Play.applicationPath.toPath());
            if (keepsSystem && !UpgradeService.isDeveloperClone(program.toFile())) readOnly.add(program);
            var trust = SecretProxy.trustFolder();
            if (trust != null) readOnly.add(SandboxHiddenRoots.canonical(trust));
            var fence = new MainFence(List.copyOf(readOnly), SandboxHiddenRoots.canonical(workspaceRoot.toPath()),
                    SandboxHiddenRoots.secrets(), List.of(), ProcessHandle.current().pid());
            return keepsSystem ? fence.keepingSystem() : fence;
        }

        /** Why a coding run cannot work in {@code folder}, canonical, behind this fence, or null when it can. */
        public @Nullable String runFolderRejection(Path folder) {
            if (openAsRoot.isEmpty() || folder.startsWith(writable)) return null;
            if (!keepsAsSystem(folder) && !beneathOrAt(folder, readOnly)) return null;
            return ("a coding run cannot write in %s, which JClaw keeps read-only in a container; in Settings, Coding, set"
                    + " acp.workdir to a folder in the home folder or in one mounted at the top level, such as /media, or clear"
                    + " it to use the agent's workspace").formatted(folder);
        }

        /** This fence with {@code more}, canonical, neither readable nor writable either. */
        public MainFence withHidden(List<Path> more) {
            if (more.isEmpty()) return this;
            var all = new LinkedHashSet<>(hidden);
            all.addAll(more);
            return new MainFence(readOnly, writable, List.copyOf(all), readable, jvmPid, launchServices, programs,
                    ownFolders, openAsRoot);
        }

        /** This fence with {@code more} paths readable, never writable, after the ones it has. */
        public MainFence withReadable(List<Path> more) {
            if (more.isEmpty()) return this;
            var all = new ArrayList<>(readable);
            all.addAll(more);
            return new MainFence(readOnly, writable, hidden, List.copyOf(all), jvmPid, launchServices, programs, ownFolders,
                    openAsRoot);
        }

        public MainFence withLaunchServices() {
            return new MainFence(readOnly, writable, hidden, readable, jvmPid, true, programs, ownFolders, openAsRoot);
        }

        /** This fence with {@code folders}, canonical, its process's own ({@link #ownFolders}). */
        public MainFence withOwnFolders(List<Path> folders) {
            if (folders.isEmpty()) return this;
            var all = new ArrayList<>(ownFolders);
            all.addAll(folders.stream().map(SandboxHiddenRoots::canonical).toList());
            return new MainFence(readOnly, writable, hidden, readable, jvmPid, launchServices, programs, List.copyOf(all),
                    openAsRoot);
        }

        /**
         * This fence with {@code lock}'s paths locked, but for those the fence keeps as they are: a path that is or holds
         * one of its own, which a lock would make read-only or, bound on Linux from the host, show again; a path in a
         * hidden folder, which a Linux bind would show; and one already read-only, outside the workspaces. The
         * workspaces' own folder takes no pin unless it is sealed: the fence keeps it in place itself, as a mount point on
         * Linux and by {@link #macStayInPlace} on macOS.
         */
        public MainFence withPrograms(ProgramLock lock) {
            var own = ownPaths();
            return new MainFence(readOnly, writable, hidden, readable, jvmPid, launchServices, lock.keeping(this::mayLock,
                    p -> (!own.contains(p) || p.equals(writable) && lock.seals(p)) && !beneathOrAt(p, hidden)
                            && !alreadyReadOnly(p)), ownFolders, openAsRoot);
        }

        /** Whether {@link #withPrograms} keeps {@code path} locked. */
        public boolean mayLock(Path path) {
            return ownPaths().stream().noneMatch(p -> p.startsWith(path)) && !beneathOrAt(path, hidden)
                    && !alreadyReadOnly(path);
        }

        private List<Path> ownPaths() {
            var own = new ArrayList<>(readOnly);
            own.add(writable);
            own.addAll(hidden);
            own.addAll(readable);
            return own;
        }

        private boolean alreadyReadOnly(Path path) {
            return beneathOrAt(path, readOnly) && !path.startsWith(writable);
        }

        private static boolean beneathOrAt(Path path, List<Path> roots) {
            return roots.stream().anyMatch(path::startsWith);
        }

        /** The folders of its own the fence mounts something over on Linux, the last mounted first. */
        private Stream<Path> mountedOver() {
            return Stream.of(hidden, List.of(writable), readOnly).flatMap(List::stream);
        }

        /** Whether the fence's own mounts leave {@code folder} free to be renamed on Linux, where no mount point is. */
        private boolean leavesRenamable(Path folder) {
            return !folder.equals(writable) && !beneathOrAt(folder, hidden) && !alreadyReadOnly(folder);
        }

        /**
         * Which folder below {@code folder} takes the view that keeps it in place: one of {@link #mountedOver}, else one
         * of {@code emptied}, those of the services, or null for none.
         */
        private @Nullable Path viewPointBelow(Path folder, List<Path> emptied) {
            return Stream.concat(mountedOver(), emptied.stream()).filter(p -> p.startsWith(folder) && !p.equals(folder))
                    .findFirst().orElse(null);
        }
    }

    /**
     * What a loosened stdio MCP server's start runs, locked for the processes behind the Main Agent's fence (JF-731) and
     * for the {@code exec} runs confined to a workspace (JF-791):
     * while a server runs without the fence, may read files in JClaw's own folders or may open apps, a command that
     * changed its program would have that program do what the operator let the server do, at its next start.
     * {@code mcp.LoosenedServerPrograms} finds the paths, canonical, as Seatbelt and bwrap match them.
     *
     * @param locked    paths a process neither changes nor makes, each a file, or a folder with all it holds
     * @param pinned    the folders above a locked path a process could rename or make, which would carry the path away
     *                  or put a link of its own at its name: the process makes, renames or removes none, and on
     *                  Linux JClaw makes a missing one first ({@link #makeMissingPinnedFolders}). Shallowest first,
     *                  each {@code sealed} one among them, since the seal takes its pin's place. On macOS the Main
     *                  Agent's shell under {@link #SHELL_SANDBOX_KEY} pins its workspace and the folders above it too.
     * @param sealed    the pinned folders Linux binds read-only ({@link SealedFolder})
     * @param ownCaches whether the process gets package caches of its own, as a confined run does, since the
     *                  operator's npm or uv caches are locked
     */
    public record ProgramLock(List<LockedPath> locked, List<Path> pinned, List<SealedFolder> sealed, boolean ownCaches) {

        public static final ProgramLock NONE = new ProgramLock(List.of(), List.of(), false);

        public ProgramLock {
            pinned = Stream.concat(pinned.stream(), sealed.stream().map(SealedFolder::folder)).distinct()
                    .sorted(Comparator.comparingInt(Path::getNameCount)).toList();
        }

        /** A lock that seals no folder. */
        public ProgramLock(List<LockedPath> locked, List<Path> pinned, boolean ownCaches) {
            this(locked, pinned, List.of(), ownCaches);
        }

        private boolean seals(Path folder) {
            return sealed.stream().anyMatch(s -> s.folder().equals(folder));
        }

        /** Whether a Linux sandbox binds anything for this lock ({@link #lockedMount}). */
        private boolean binds() {
            return !pinned.isEmpty() || locked.stream().anyMatch(l -> !lockedMount(l).isEmpty());
        }

        /** This lock on the locked paths and the pinned folders kept, a sealed folder among these. */
        private ProgramLock keeping(Predicate<Path> path, Predicate<Path> folder) {
            return new ProgramLock(locked.stream().filter(l -> path.test(l.path())).toList(),
                    pinned.stream().filter(folder).toList(),
                    sealed.stream().filter(s -> folder.test(s.folder())).toList(), ownCaches);
        }

        /** This lock with {@code folders} pinned as well. */
        private ProgramLock pinning(SortedSet<Path> folders) {
            return new ProgramLock(locked, Stream.concat(pinned.stream(), folders.stream()).toList(), sealed, ownCaches);
        }

        /** Whether {@code canonical} is a locked path or lies in one. */
        public boolean covers(Path canonical) {
            return covers(canonical, false);
        }

        /**
         * {@link #covers(Path)}, each name compared ignoring letter case where {@code ignoreCase}: on such a volume a
         * case variant of a missing locked path is that path, which canonicalizing leaves as typed and Seatbelt refuses
         * (measured on APFS).
         */
        public boolean covers(Path canonical, boolean ignoreCase) {
            return locked.stream().anyMatch(l -> within(canonical, l.path(), ignoreCase));
        }

        /** Whether {@code canonical} is covered or holds a locked path, so replacing it whole changes one. */
        public boolean reaches(Path canonical, boolean ignoreCase) {
            return locked.stream().anyMatch(l -> within(canonical, l.path(), ignoreCase)
                    || within(l.path(), canonical, ignoreCase));
        }

        private static boolean within(Path path, Path folder, boolean ignoreCase) {
            if (!ignoreCase) return path.startsWith(folder);
            if (path.isAbsolute() != folder.isAbsolute() || path.getNameCount() < folder.getNameCount()) return false;
            for (int i = 0; i < folder.getNameCount(); i++) {
                if (!folded(path.getName(i)).equals(folded(folder.getName(i)))) return false;
            }
            return true;
        }

        // APFS also takes a name in either Unicode normal form as the same name.
        private static String folded(Path name) {
            return Normalizer.normalize(name.toString(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        }
    }

    /**
     * A pinned folder that a locked link, or a locked name nothing holds yet, sits in, and that only its mode keeps
     * JClaw's user, who owns it, from writing (JF-829). The process could make it writable, and on Linux no mount holds
     * either kind of entry, so there the folder is bound read-only, where {@code chmod} fails (EROFS). macOS needs no
     * more than the rule on each entry.
     *
     * @param subfolders the folders in it, bound back writable: the process wrote in them before
     */
    public record SealedFolder(Path folder, List<Path> subfolders) {}

    /**
     * A {@link ProgramLock} path and what stood there when the lock was made. On Linux bwrap makes a mount's missing
     * destination on the host, so a missing path is made, empty and read-only to the process, only where the process
     * could make it; a mount lands where a link leads, never on the link, so a {@link Shape#LINK} is locked on macOS
     * alone (its target is a path of the lock's own); and an {@link Shape#ABSENT} path, one whose empty stand-in would
     * itself change what a runner does, as an empty {@code package.json} would, or would be left in a folder its owner
     * made read-only ({@link SealedFolder}), is refused on macOS and made nowhere on Linux. On Linux the loosened
     * server's own start is refused instead, where a link or a project file could have moved
     * ({@code mcp.LoosenedServerPrograms#startRefusal}, JF-797).
     */
    public record LockedPath(Path path, Shape shape) {
        public enum Shape { PRESENT, LINK, MISSING_FILE, MISSING_FOLDER, ABSENT }
    }

    /**
     * Wrap the Main Agent's {@code exec} when {@link #SHELL_SANDBOX_KEY} does not confine it (JF-325). The command
     * keeps everything it had, network, home folder and paths outside the workspace included, except JClaw's own
     * files ({@link MainFence}), the services that run as JClaw's own user and would start a process for it outside
     * the fence (on Linux {@link #mainFenceServiceMounts} and the cookies of the X display and its session manager,
     * {@link #displayCookies}, on macOS a tmux server, a screen session, LaunchServices and an app's Apple Events,
     * {@link #mainFenceMacosProfile}) and, on Linux, a SIGQUIT to JClaw ({@link MainFenceSignalFilter}) and, where the
     * kernel can refuse them, a signal to any process outside and an abstract socket's service
     * ({@link MainFenceLandlock}). It fails closed: where no sandbox starts, or the kernel offers one of the last two
     * and it cannot be applied, the run is refused, never launched unfenced.
     * The {@link #setCustomAgentOverrideForTest} override applies here as it does to a custom agent's run.
     *
     * @param environment the command's whole environment, which on Linux the processes outside the sandbox get only in
     *                    part ({@link #withStartVariablesInside})
     * @throws SandboxUnavailableException with the bare reason when no sandbox can start here, or on Linux, as
     *         {@link FenceHeldUpException}, while the fence's read of a running process has waited
     *         {@link SessionCookieScan#READ_LIMIT}
     */
    public static FencedStart wrapMainFence(List<String> argv, File workspaceRoot, Map<String, String> environment) {
        return wrapMainFence(argv, workspaceRoot, environment, ProgramLock.NONE);
    }

    /**
     * {@link #wrapMainFence(List, File, Map)} with {@code programs} locked against the command (JF-731), as
     * {@link MainFence#withPrograms} keeps them.
     */
    public static FencedStart wrapMainFence(List<String> argv, File workspaceRoot, Map<String, String> environment,
                                            ProgramLock programs) {
        return wrapMainFence(argv, workspaceRoot, environment, programs, false);
    }

    /**
     * {@link #wrapMainFence(List, File, Map, ProgramLock)} where, with {@code macAutomation}, the command may open and
     * control Mac apps (JF-1683): LaunchServices is open to it and {@link #MAC_AUTOMATION} runs outside the fence, which
     * holds for every other program it runs. Linux has neither, so there it changes nothing.
     */
    static FencedStart wrapMainFence(List<String> argv, File workspaceRoot, Map<String, String> environment,
                                     ProgramLock programs, boolean macAutomation) {
        return wrapFenced(macAutomation ? FenceShape.MAIN_MAC_AUTOMATION : FenceShape.MAIN, argv, workspaceRoot, List.of(),
                macAutomation, environment, programs, List.of());
    }

    /**
     * Wrap a coding run {@link #ACP_SANDBOX_KEY} does not confine (JF-1241) in {@link MainFence#codingRun}: it reads
     * and writes all but JClaw's secret folders, JClaw's own {@code .git} and {@code .claude} included, so a run the
     * operator asks to work on JClaw does so as a developer's session does. The rest of the Main Agent's fence holds,
     * so the run starts no process outside it, and {@code programs} are locked against it as against the Main Agent's
     * commands, since a loosened stdio MCP server runs them outside any fence (JF-731). It fails closed as
     * {@link #wrapMainFence} does, and honors {@link #setCustomAgentOverrideForTest} the same way.
     *
     * @throws SandboxUnavailableException with the bare reason when no sandbox can start here
     */
    public static FencedStart wrapCodingRunFence(List<String> argv, File workspaceRoot, Map<String, String> environment,
                                                 ProgramLock programs) {
        return wrapFenced(FenceShape.CODING_RUN, argv, workspaceRoot, List.of(), false, environment, programs, List.of());
    }

    /**
     * A process to start behind the Main Agent's fence: its argv, and the whole environment of the process JClaw starts,
     * which is not the command's own where steps outside the sandbox come first ({@link #withStartVariablesInside}).
     */
    public record FencedStart(List<String> argv, Map<String, String> environment) {}

    /**
     * Wrap a stdio MCP server's command in the Main Agent's fence (JF-396): the operator and the Main Agent both add
     * servers, so an unfenced one would be the Main Agent's route around {@link #wrapMainFence}. {@code readable} are
     * the files inside JClaw's hidden folders the operator lets this server read, canonical; they stay read-only. It
     * fails closed as {@link #wrapMainFence} does, and honors {@link #setCustomAgentOverrideForTest} the same way.
     *
     * @param mayOpenApps whether the operator lets this server open apps: on macOS its fence leaves LaunchServices
     *                    open ({@link MainFence#launchServices}), and on Linux, which has none, it changes nothing
     * @param environment the server's whole environment, as {@link #wrapMainFence} takes it
     * @throws SandboxUnavailableException with the bare reason when no sandbox can start here, or as
     *         {@link #wrapMainFence} refuses one
     */
    public static FencedStart wrapMcpServer(List<String> argv, File workspaceRoot, List<Path> readable,
                                            boolean mayOpenApps, Map<String, String> environment) {
        return wrapMcpServer(argv, workspaceRoot, readable, mayOpenApps, environment, ProgramLock.NONE);
    }

    /**
     * {@link #wrapMcpServer(List, File, List, boolean, Map)} with {@code programs} locked against the server, as for a
     * server the Main Agent's commands can start, whose fence the operator has not loosened (JF-731).
     */
    public static FencedStart wrapMcpServer(List<String> argv, File workspaceRoot, List<Path> readable,
                                            boolean mayOpenApps, Map<String, String> environment, ProgramLock programs) {
        return wrapMcpServer(argv, workspaceRoot, readable, mayOpenApps, environment, programs, List.of());
    }

    /**
     * {@link #wrapMcpServer(List, File, List, boolean, Map, ProgramLock)} with {@code ownFolders} inside a hidden folder
     * opened to the server alone, for reading and writing: a loosened server's own runner files (JF-731).
     */
    @SuppressWarnings("java:S107") // one server's whole fence, each part resolved by the caller
    public static FencedStart wrapMcpServer(List<String> argv, File workspaceRoot, List<Path> readable,
                                            boolean mayOpenApps, Map<String, String> environment, ProgramLock programs,
                                            List<Path> ownFolders) {
        return wrapFenced(FenceShape.MCP_SERVER, argv, workspaceRoot, readable, mayOpenApps, environment, programs,
                ownFolders);
    }

    /** Which fence built on the Main Agent's a process starts behind, and what sets its tmux folder apart. */
    private enum FenceShape {
        /** The Main Agent's commands (JF-325). */
        MAIN(List.of()),
        /** The Main Agent's commands while the operator lets them control Mac apps (JF-1683). */
        MAIN_MAC_AUTOMATION(List.of("mac-automation")),
        /** A stdio MCP server (JF-396), its sandbox on, so JClaw's own {@code .git} and {@code .claude} hidden (JF-1241). */
        MCP_SERVER(List.of("hides-repository")),
        /** A coding run the ACP sandbox leaves unconfined (JF-1241). */
        CODING_RUN(List.of("coding-run"));

        /**
         * What {@link #fenceTmuxName} hashes for this shape: each fence that differs from the Main Agent's, in what it
         * hides or may write, keeps a tmux folder of its own, so no process attaches to a server another fence started.
         */
        private final List<String> tmuxGrants;

        FenceShape(List<String> tmuxGrants) {
            this.tmuxGrants = tmuxGrants;
        }

        MainFence fence(File workspaceRoot) {
            return switch (this) {
                case MAIN, MAIN_MAC_AUTOMATION -> MainFence.mainAgent(workspaceRoot);
                case MCP_SERVER -> MainFence.current(workspaceRoot).withHidden(SandboxHiddenRoots.repository());
                case CODING_RUN -> MainFence.codingRun(workspaceRoot);
            };
        }
    }

    @SuppressWarnings("java:S107") // one fence's whole shape, each part resolved by the caller
    private static FencedStart wrapFenced(FenceShape shape, List<String> argv, File workspaceRoot,
                                          List<Path> extraReadable, boolean launchServices,
                                          Map<String, String> environment, ProgramLock programs,
                                          List<Path> ownFolders) {
        var override = Objects.requireNonNull(CUSTOM_AGENT_OVERRIDE.get());
        if (override == CustomAgentOverride.PASSTHROUGH) return new FencedStart(argv, Map.copyOf(environment));
        if (override.unavailableReason() != null) throw new SandboxUnavailableException(override.unavailableReason());
        var ready = availability();
        if (!ready.available()) throw new SandboxUnavailableException(ready.reason());
        var fence = shape.fence(workspaceRoot).withReadable(extraReadable).withPrograms(programs)
                .withOwnFolders(ownFolders);
        if (launchServices) fence = fence.withLaunchServices();
        if (ready.mechanism().equals(BWRAP)) {
            var bwrap = onJclawPath(BWRAP, System.getenv("PATH"));
            var filter = mainFenceSignalFilter();
            var perms = mainFenceTakesPerms();
            requireFilterLoads(bwrap, filter, "'" + BWRAP + "' cannot load the Main Agent's signal filter: %s");
            var landlock = MainFenceLandlock.step(mainFenceLandlockProbe(RUNS_AS_ROOT));
            makeMissingPinnedFolders(fence.programs());
            var existing = existingServiceFolders(UID, Objects.requireNonNull(SandboxHiddenRoots.lexical(LINUX_TMP)));
            // A tmpfs needs its mount point, so only the secret folders that exist are hidden. Nor is a read-only one that
            // is missing named: bwrap would make it on the host to mount a view in it (keptInPlace). The secret folders
            // come first, since that makes a backup folder that is missing, and one kept elsewhere is read-only.
            var hidden = linuxHiddenRoots(ownSecretFolders(), fence.hidden());
            var present = new MainFence(present(fence.readOnly()), fence.writable(), hidden, fence.readable(),
                    fence.jvmPid(), fence.launchServices(), fence.programs(), fence.ownFolders(), fence.openAsRoot());
            var services = mainFenceServiceMounts(UID, existing,
                    RUNS_AS_ROOT ? linuxOwnRuntimeHere(SubprocessEnv.filteredHostEnv().get("PATH")) : null, perms);
            var display = DISPLAY_ENVIRONMENT_FOR_TEST.isBound() ? DISPLAY_ENVIRONMENT_FOR_TEST.get()
                    : new DisplayEnvironment(System.getenv(), System.getProperty("user.home", ""), null);
            var session = Objects.requireNonNullElse(display.scan(), SessionCookieScan.RUNNING).names(UID);
            var cookies = displayCookies(display.variables(), display.userHome(), session, services);
            var inside = withStartVariablesInside(argv, environment, SubprocessEnv.filteredHostEnv(), landlock);
            var opened = landlock == null ? present : present.withReadable(landlock.files());
            var attachSocket = ownAttachSocket();
            return new FencedStart(withSignalFilter(mainFenceLinuxArgv(inside.argv(), opened, attachSocket,
                    RUNS_AS_ROOT, services, cookies, foldersKeptInPlace(cookies, opened, attachSocket, services, UID)),
                    bwrap, filter), inside.environment());
        }
        var tmux = fenceTmuxFolder(System.getProperty("java.io.tmpdir", ""), fence.jvmPid(), extraReadable, launchServices,
                shape.tmuxGrants);
        // sandbox-exec is a platform binary: dyld loads no DYLD_ library into it and passes none on (measured, JF-707).
        var profile = mainFenceMacosProfile(fence, tmux) + macOwnLinksStayInPlace()
                + (shape == FenceShape.MAIN_MAC_AUTOMATION ? macOutsideSandbox(MAC_AUTOMATION) : "");
        return new FencedStart(mainFenceMacosArgv(argv, profile, tmux), Map.copyOf(environment));
    }

    /**
     * The Main Agent's {@code sandbox-exec} argv, public so a test can pin it: the profile, then {@code /usr/bin/env}
     * giving the command's own tmux {@code tmuxFolder}, or taking away any {@code TMUX_TMPDIR} where there is none, so
     * its tmux meets the refused default folder rather than one the host's environment named. It takes away
     * {@code TMUX} too: in a JClaw started inside a tmux pane it names the pane's server, in the refused default folder,
     * which a tmux client given neither {@code -L} nor {@code -S} connects to in place of its own.
     */
    public static List<String> mainFenceMacosArgv(List<String> argv, MainFence fence, @Nullable Path tmuxFolder) {
        return mainFenceMacosArgv(argv, mainFenceMacosProfile(fence, tmuxFolder), tmuxFolder);
    }

    private static List<String> mainFenceMacosArgv(List<String> argv, String profile, @Nullable Path tmuxFolder) {
        var out = new ArrayList<String>(List.of(SANDBOX_EXEC, "-p", profile, MAC_ENV, "-u", "TMUX"));
        out.addAll(tmuxFolder == null ? List.of("-u", "TMUX_TMPDIR") : List.of("TMUX_TMPDIR=" + tmuxFolder));
        out.addAll(argv);
        return List.copyOf(out);
    }

    /**
     * Where the fenced command's own tmux listens on macOS, its {@code TMUX_TMPDIR}, public so a test can give it a
     * temp folder of its own: the fence refuses tmux's default folder ({@link #MAC_DENY_SAME_USER_SERVICES}), and a
     * server the command starts here runs behind the fence too. Named by {@link #fenceTmuxName}, and the fence refuses
     * every other such folder ({@link #macDenyOtherFenceFolders}), since a server one holds runs behind the rules of
     * the fence that started it: an earlier JClaw's, whose rule against an attach names that JClaw's pid, or one that
     * may do more. The temp folder's links are resolved, as Seatbelt matches the folder. Anything at the name that
     * is not a folder is removed first, so the command's own tmux has a folder to use. That guarantees nothing, since
     * a fenced command can put a link back at any time: what keeps the refused folders out of reach is the profile's
     * deny rules, which hold wherever a link leads. Where the folder cannot be made tmux reports it and the command
     * still runs. Making the folder also removes those of JClaw processes no longer running
     * ({@link #removeStaleFenceTmuxFolders}).
     *
     * @param readable       the files the fence lets the command read beyond the Main Agent's ({@link #wrapMcpServer})
     * @param launchServices whether the fence leaves LaunchServices open ({@link MainFence#launchServices})
     * @return null where {@code tempDir} is not an absolute path: the command then gets no {@code TMUX_TMPDIR}, and its
     *         tmux meets the refused default folder
     */
    public static @Nullable Path fenceTmuxFolder(String tempDir, long jvmPid, List<Path> readable, boolean launchServices) {
        return fenceTmuxFolder(tempDir, jvmPid, readable, launchServices, List.of());
    }

    /** {@link #fenceTmuxFolder(String, long, List, boolean)} for a fence whose shape adds {@code shapeGrants}. */
    public static @Nullable Path fenceTmuxFolder(String tempDir, long jvmPid, List<Path> readable, boolean launchServices,
                                                 List<String> shapeGrants) {
        var lexical = SandboxHiddenRoots.lexical(tempDir);
        if (lexical == null || !lexical.isAbsolute()) return null;
        var temp = SandboxHiddenRoots.canonical(lexical);
        var folder = temp.resolve(fenceTmuxName(jvmPid, readable, launchServices, shapeGrants));
        try {
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(folder);
                Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                removeStaleFenceTmuxFolders(temp, jvmPid);
            }
        } catch (IOException _) {
            // Left to tmux to report: the folder only spares the command's own tmux the refused default one.
        }
        return folder;
    }

    /**
     * A {@link #fenceTmuxFolder}'s name, public so a test can pin it: {@code jclaw-fence-<jvmPid>}, and for a fence
     * that may do more than the Main Agent's, read {@code readable} or have LaunchServices open an app, a suffix of
     * the first 8 hex digits of the SHA-256 of those paths, sorted, then for LaunchServices {@code lsopen}, which no
     * absolute path is, joined by NUL, so the Main Agent's commands reach no tmux server such a fence started.
     */
    public static String fenceTmuxName(long jvmPid, List<Path> readable, boolean launchServices) {
        return fenceTmuxName(jvmPid, readable, launchServices, List.of());
    }

    /**
     * {@link #fenceTmuxName(long, List, boolean)} with {@code shapeGrants}, names no absolute path is, hashed after
     * {@code lsopen}: a fence that hides or may write what the Main Agent's does not (JF-1241) keeps a folder apart
     * whichever of the two does more.
     */
    public static String fenceTmuxName(long jvmPid, List<Path> readable, boolean launchServices,
                                       List<String> shapeGrants) {
        var name = FENCE_TMUX_PREFIX + jvmPid;
        if (readable.isEmpty() && !launchServices && shapeGrants.isEmpty()) return name;
        var grants = new ArrayList<>(readable.stream().map(Path::toString).sorted().toList());
        if (launchServices) grants.add(LAUNCH_SERVICES_GRANT);
        grants.addAll(shapeGrants);
        var joined = String.join("\0", grants);
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8));
            return name + "-" + HexFormat.of().formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JDK has SHA-256", e);
        }
    }

    /**
     * What a coding run the operator approved to edit JClaw's own files may reach (JF-339), as canonical paths, the
     * form Seatbelt and bwrap match.
     *
     * @param checkout  the one folder it writes besides the temp folders and its harness's own state: JClaw's
     *                  application folder, which on a source install is the checkout
     * @param readOnly  inside {@code checkout}, what it reads but never writes, whether or not each exists yet: what
     *                  runs as the operator outside the run, unreviewed, which {@code git diff} may never show. Git runs
     *                  {@code .githooks/} at the next commit and {@code .git/config} names the hooks path and aliases
     *                  (the operator's ruling D6a); Claude Code runs the hooks {@code .claude/}'s settings name, the
     *                  gitignored {@code settings.local.json} included, on every tool call in the checkout or a worktree
     *                  in {@code .claude/worktrees/}, and the one in the tracked settings is
     *                  {@code bin/policy-guard.mjs} (the operator's ruling of 2026-12-05 on JF-339). The pre-push hook
     *                  runs the checkout's own {@code bin/select-tests.mjs}, and {@code /deploy} its
     *                  {@code bin/jira-release.mjs} (JF-1498). Every other path git ignores is here too but the hidden
     *                  folders, the run's scratch and its test results (the operator's rulings of 2026-12-06): the jars
     *                  in {@code lib/} and the classes in {@code precompiled/} JClaw loads at its next start, the web
     *                  interface in {@code public/spa/}, the sidecars' Python environments, and the lint-staged in
     *                  {@code frontend/node_modules} the pre-commit hook runs. The run leaves its changes uncommitted.
     * @param hidden    neither readable nor writable, inside {@code checkout} as well: JClaw's secret folders
     *                  ({@link SandboxHiddenRoots#secrets()}), {@code logs/} among them, since logs written before
     *                  the secret mask can hold lines that carry credentials (the operator's ruling of 2026-12-08 on
     *                  JF-339), and every agent's workspace, whose persona files an agent's own edit waits on the
     *                  operator to change (JF-136, D6a)
     * @param ownCopies the run's scratch that runs code outside it, which it never changes in the checkout: Gradle's
     *                  configuration cache and build folder, which the next build loads and whose classes jclaw.sh runs,
     *                  the classes Play loads from {@code tmp/} at its next start, and the {@code frontend/.nuxt} the
     *                  pre-commit hook's ESLint imports. The run gets its own of each where it can: an empty one on
     *                  Linux, and on macOS, where Seatbelt cannot put another folder at a path, its Gradle's in its
     *                  temp folder ({@link #newJclawEditGradleHome}), while there {@code tmp/} and {@code .nuxt} stay
     *                  as they are, unwritable
     * @param ignored   what git ignores in {@code checkout} that the run only reads, so not the {@code hidden} folders,
     *                  {@link #ownCopies} or its {@link #TEST_RESULTS}: each at its own path, a folder standing for all
     *                  it holds, and {@code readOnly} holds it or a folder around it
     * @param developer whether the run starts behind {@link #wrapCodingRunFence} rather than {@link #wrapJclawEdit}, as
     *                  {@link #developersFenceApplies} decides: it works on JClaw as a developer's session does, with
     *                  only JClaw's secret folders hidden and nothing read-only in the checkout (the operator's rulings
     *                  of 2026-12-18, JF-1248)
     */
    public record JclawEditFence(Path checkout, List<Path> readOnly, List<Path> hidden, List<Path> ownCopies,
                                 List<Path> ignored, boolean developer) {

        /**
         * What inside the checkout an approved run reads but never writes whether or not git ignores it: folders and
         * a few files a bundle install, which has no repository to ask, keeps too, and the ignored ones whose absence
         * the listing would miss but macOS still keeps unmade, among them what a tool the operator runs in the checkout
         * loads on its own once it exists: Claude Code's {@code .mcp.json}, Codex's {@code .agents/}, the editors'
         * folders and the {@code .env} Nuxt reads.
         */
        public static final List<String> READ_ONLY = List.of(".git", ".githooks", ".claude", "bin/policy-guard.mjs",
                "bin/jira-release.mjs", "bin/select-tests.mjs", "lib", "precompiled", "frontend/node_modules", "public/spa",
                "public/apps", ".sandcastle/node_modules", ".mcp.json", ".agents", ".vscode", ".idea", "frontend/.env");

        /** {@link #ownCopies}, inside the checkout. */
        public static final List<String> OWN_COPIES = List.of(".gradle", "build", "tmp", "frontend/.nuxt");

        /** Ignored folders the run's tests write their results to, which stay writable where they are. */
        public static final List<String> TEST_RESULTS = List.of("test-result", "coverage", ".nyc_output",
                "frontend/test-report", "frontend/test-results", "frontend/playwright-report", "frontend/coverage");

        public JclawEditFence(Path checkout, List<Path> readOnly, List<Path> hidden) {
            this(checkout, readOnly, hidden, List.of());
        }

        public JclawEditFence(Path checkout, List<Path> readOnly, List<Path> hidden, List<Path> ownCopies) {
            this(checkout, readOnly, hidden, ownCopies, List.of(), false);
        }

        /**
         * The fence for this install: {@link #forDeveloper()} where {@link #developersFenceApplies}, else {@link #strict()}.
         *
         * @throws SandboxUnavailableException when the checkout is a git repository whose ignored paths git cannot list
         */
        public static JclawEditFence current() {
            return developersFenceApplies(JclawEditApprovals.applicationFolder()) ? forDeveloper() : strict();
        }

        /**
         * Whether a run approved to edit JClaw in {@code checkout} gets a developer's fence: only while
         * {@link #ACP_SANDBOX_KEY} leaves the operator's runs unconfined (only the operator's watched web chat starts
         * this run, so only {@code subagent.acp.sandbox=true} confines it), and only in a source checkout. A bundle
         * install has no repository to branch or commit in and no source to build, so there the fence would buy the
         * run nothing but writes to the {@code lib/} jars and {@code precompiled/} classes JClaw loads at its next
         * start (the operator's ruling of 2026-12-18). A {@code .git} file, as in a git worktree, counts.
         */
        public static boolean developersFenceApplies(Path checkout) {
            return !confines(ACP_SANDBOX_KEY, true) && isSourceCheckout(checkout);
        }

        /**
         * Whether {@code folder} is a source checkout rather than a bundle install: its {@code .git} leads to a
         * repository, a folder holding {@code HEAD} or, as in a git worktree, a file whose {@code gitdir:} line names
         * one. An empty {@code .git} folder, or a gitdir that leads nowhere, is no checkout, and a bundle install never
         * has a {@code .git} at all (the operator's ruling of 2026-12-24, JF-1384). Read from the files alone, so asking
         * spawns no git.
         */
        public static boolean isSourceCheckout(Path folder) {
            var git = folder.resolve(".git");
            if (Files.isDirectory(git, LinkOption.NOFOLLOW_LINKS)) return holdsHead(git);
            if (!Files.isRegularFile(git, LinkOption.NOFOLLOW_LINKS)) return false;
            try (var reader = Files.newBufferedReader(git)) {
                var first = reader.readLine();
                if (first == null || !first.startsWith(GITDIR)) return false;
                // A relative gitdir is relative to the folder holding the .git file, and resolve keeps an absolute one.
                return holdsHead(folder.resolve(first.substring(GITDIR.length()).strip()));
            } catch (IOException | InvalidPathException _) {
                return false;
            }
        }

        private static final String GITDIR = "gitdir:";

        private static boolean holdsHead(Path gitDir) {
            return Files.isRegularFile(gitDir.resolve("HEAD"));
        }

        /**
         * The JF-339 fence, with JClaw's own {@code .git} and {@code .claude} hidden from the run rather than read-only
         * (JF-1241), whatever {@link #ACP_SANDBOX_KEY} says.
         *
         * @throws SandboxUnavailableException as {@link #current()} does
         */
        public static JclawEditFence strict() {
            var hidden = new LinkedHashSet<>(SandboxHiddenRoots.secrets());
            hidden.add(SandboxHiddenRoots.canonical(WorkspaceFiles.workspaceRoot()));
            hidden.addAll(SandboxHiddenRoots.repository());
            return around(JclawEditApprovals.applicationFolder(), List.copyOf(hidden));
        }

        /** The fence of {@link #wrapCodingRunFence} around the checkout, as the approval prompt states it. */
        public static JclawEditFence forDeveloper() {
            return new JclawEditFence(SandboxHiddenRoots.canonical(JclawEditApprovals.applicationFolder()), List.of(),
                    SandboxHiddenRoots.secrets(), List.of(), List.of(), true);
        }

        /**
         * The fence a run the operator approved behind {@code approved} starts behind now: never looser than that one.
         * It is {@link #forDeveloper()} only where both were, and where the operator approved {@link #strict()} but
         * coding runs are unconfined by now, it is still that.
         *
         * @throws SandboxUnavailableException as {@link #current()} does
         */
        public static JclawEditFence launching(JclawEditFence approved) {
            var now = current();
            if (!now.developer()) return now.keeping(approved);
            return approved.developer() ? now : strict().keeping(approved);
        }

        /**
         * The fence around {@code checkout} with what git ignores there read-only, hiding {@code hidden}. A folder with
         * no {@code .git} is no repository, as on a bundle install, and only {@link #READ_ONLY} is kept from writes.
         *
         * @throws SandboxUnavailableException when {@code checkout} has a {@code .git} and git cannot list what it ignores
         */
        public static JclawEditFence around(Path checkout, List<Path> hidden) {
            var root = SandboxHiddenRoots.canonical(checkout);
            // Any .git, a doubtful one too, goes to git, which refuses one it cannot read rather than fence it as a bundle.
            if (!Files.exists(root.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) return of(root, hidden, List.of());
            var ignored = GitCheckout.ignoredPaths(root);
            if (ignored == null) {
                throw new SandboxUnavailableException(("sandbox: git could not list what %s ignores, which the run may"
                        + " not change").formatted(root));
            }
            return of(root, hidden, ignored);
        }

        /** The fence around {@code checkout}, with {@link #READ_ONLY} and {@link #OWN_COPIES} in it, hiding {@code hidden}. */
        public static JclawEditFence of(Path checkout, List<Path> hidden) {
            return of(checkout, hidden, List.of());
        }

        /**
         * {@link #of(Path, List)} with {@code ignored}, git's names for what it ignores relative to {@code checkout},
         * read-only as well, but for what is hidden, the run's own or its test results, and what a read-only entry
         * already holds. Every entry is kept at its own path, and a link at the path it leads to as well.
         */
        public static JclawEditFence of(Path checkout, List<Path> hidden, List<String> ignored) {
            var root = SandboxHiddenRoots.canonical(checkout);
            var ownCopies = OWN_COPIES.stream().map(name -> entry(root, name)).toList();
            var open = new ArrayList<Path>(hidden);
            open.addAll(ownCopies);
            open.addAll(TEST_RESULTS.stream().map(name -> entry(root, name)).toList());
            var readOnly = new LinkedHashSet<Path>();
            for (var name : READ_ONLY) keepEntry(readOnly, root, open, entry(root, name));
            var closed = new LinkedHashSet<Path>();
            for (var name : ignored) {
                var path = entry(root, name);
                keepEntry(readOnly, root, open, path);
                if (open.stream().noneMatch(path::startsWith)) keep(closed, path);
            }
            return new JclawEditFence(root, List.copyOf(readOnly), hidden, ownCopies, List.copyOf(closed), false);
        }

        /**
         * This fence with what {@code approved} kept read-only kept too: the fence the operator approved, worked out
         * when the request was raised, so a path it listed that went while the request waited is still not the run's.
         */
        public JclawEditFence keeping(JclawEditFence approved) {
            var kept = new LinkedHashSet<>(readOnly);
            for (var path : approved.readOnly()) {
                if (path.startsWith(checkout) && ownCopies.stream().noneMatch(path::startsWith)) keep(kept, path);
            }
            return new JclawEditFence(checkout, List.copyOf(kept), hidden, ownCopies, ignored, false);
        }

        /**
         * {@link #keep}s {@code path} and, where it is a link, the path it leads to, each only inside {@code root} and
         * outside {@code open}: on macOS a rule on the link's path stops its removal but not writes through it, and one
         * on its target the reverse. Outside the checkout the rest of the sandbox decides, and on Linux a read-only
         * bind there would bring back what the run's own {@code $HOME} covers.
         */
        private static void keepEntry(Set<Path> readOnly, Path root, List<Path> open, Path path) {
            for (var p : List.of(path, SandboxHiddenRoots.canonical(path))) {
                if (p.startsWith(root) && !p.equals(root) && open.stream().noneMatch(p::startsWith)) keep(readOnly, p);
            }
        }

        private static void keep(Set<Path> readOnly, Path path) {
            if (readOnly.stream().anyMatch(path::startsWith)) return;
            readOnly.removeIf(entry -> entry.startsWith(path));
            readOnly.add(path);
        }

        /** {@code name} in {@code root} with the links above it resolved but not the entry itself ({@link #keepEntry}). */
        private static Path entry(Path root, String name) {
            var path = root.resolve(name).normalize();
            var parent = path.getParent();
            var fileName = path.getFileName();
            return parent == null || fileName == null ? path : SandboxHiddenRoots.canonical(parent).resolve(fileName);
        }

        /**
         * The entries of {@link #unchanged()} that {@link #READ_ONLY} or {@link #OWN_COPIES} name, which the approval
         * prompt lists, as against the rest, what git ignores, which it states in one line (the operator's ruling of
         * 2026-12-08). An ignored folder holding a named entry is listed in its place, as {@link #keep} put it there.
         */
        public List<Path> namedUnchanged() {
            var named = named();
            return unchanged().stream().filter(p -> holdsNamed(named, p)).toList();
        }

        /**
         * The {@link #ignored} paths no entry of {@link #namedUnchanged()} covers, which the prompt counts as git lists
         * them: a link at its own path, and where it leads only as far as git ignores that too, though
         * {@link #keepEntry} keeps the whole of it.
         */
        public List<Path> ignoredUnchanged() {
            var named = namedUnchanged();
            return ignored.stream().filter(p -> named.stream().noneMatch(p::startsWith)).toList();
        }

        private static boolean holdsNamed(Set<Path> named, Path entry) {
            return named.stream().anyMatch(n -> n.startsWith(entry));
        }

        /** {@link #READ_ONLY} and {@link #OWN_COPIES} as {@link #of} keeps them, each also where a link at it leads. */
        private Set<Path> named() {
            var out = new HashSet<Path>();
            for (var name : READ_ONLY) addNamed(out, name);
            for (var name : OWN_COPIES) addNamed(out, name);
            return out;
        }

        private void addNamed(Set<Path> out, String name) {
            var path = entry(checkout, name);
            out.add(path);
            out.add(SandboxHiddenRoots.canonical(path));
        }

        /** What in the checkout the run never changes, as the approval prompt lists it: {@link #readOnly}, then {@link #ownCopies}. */
        public List<Path> unchanged() {
            var out = new ArrayList<>(readOnly);
            out.addAll(ownCopies);
            return List.copyOf(out);
        }

        /** The hidden folders inside {@link #checkout}, outermost only and sorted. */
        public List<Path> hiddenInside() {
            var inside = hidden.stream().filter(p -> p.startsWith(checkout) && !p.equals(checkout)).distinct().toList();
            return inside.stream()
                    .filter(p -> inside.stream().noneMatch(outer -> !outer.equals(p) && p.startsWith(outer)))
                    .sorted().toList();
        }

        /** The hidden folders outside {@link #checkout}, sorted. */
        public List<Path> hiddenOutside() {
            return hidden.stream().filter(p -> !p.startsWith(checkout)).distinct().sorted().toList();
        }

        /**
         * The folders between an {@link #unchanged} entry and the checkout, outermost first, once each: moving one aside
         * would carry the entry away from the path its rule names, to be changed there and moved back.
         */
        public List<Path> aboveUnchanged() {
            var out = new LinkedHashSet<Path>();
            for (var p : unchanged()) {
                var chain = new ArrayList<Path>();
                for (var up = p.getParent(); up != null && up.startsWith(checkout) && !up.equals(checkout); up = up.getParent()) {
                    chain.addFirst(up);
                }
                out.addAll(chain);
            }
            return List.copyOf(out);
        }
    }

    /**
     * What an approved self-edit run writes outside the checkout, as the approval prompt names it (AC4): on macOS its
     * harness's own state ({@code allowances}) and the shared temp folders; on Linux nothing, where its home folder and
     * {@code /tmp} are tmpfs mounts of its own that go with it, and its harness's state is bound read-only.
     */
    public static List<String> jclawEditWritableOutside(List<String> allowances) {
        if (!SANDBOX_EXEC.equals(availability().mechanism())) return List.of();
        var home = System.getProperty("user.home", "");
        return Stream.concat(allowances.stream().map(a -> absHome(home, a)), MAC_SHARED_TEMP.stream()).toList();
    }

    /**
     * The secrets in the home folder every confined run is denied, relative to it. On Linux the run's home folder is an
     * empty tmpfs, so they are hidden with the rest of it.
     */
    public static List<String> homeSecrets() {
        return DENY_READ_HOME;
    }

    /**
     * Refuses a coding run {@link #ACP_SANDBOX_KEY} confines whose folder is, lies in or holds one of the
     * {@link #homeSecrets} (JF-1538). A secret counts whether or not it exists, so that no run leaves something at the
     * name of a missing one for the next run to find.
     *
     * @param folder the run's folder, its real path, which need not exist
     * @param named  its path before any link in it was followed
     * @throws SandboxUnavailableException naming the folder, the secret, each link between them and what to change
     */
    static void refuseFolderOfHomeSecret(Path folder, Path named) {
        var home = System.getProperty("user.home", "");
        for (var name : DENY_READ_HOME) {
            var secret = Way.to(Objects.requireNonNull(SandboxHiddenRoots.lexical(absHome(home, name))));
            var how = isIn(folder, secret.written()) || isIn(folder, secret.real()) ? "is or lies in" : secret.heldBy(folder);
            if (how != null) {
                throw folderRefused(named, how, secret, "a place for secrets that a confined run may not read. "
                        + FOLDER_OF_ITS_OWN);
            }
        }
    }

    /** The refusal of a coding run whose folder, named {@code named}, is to {@code place} what {@code how} says. */
    private static SandboxUnavailableException folderRefused(Path named, String how, Way place, String why) {
        var links = Stream.concat(Way.to(named).links().stream(), place.links().stream()).distinct()
                .map(Path::toString).collect(Collectors.joining(", "));
        return new SandboxUnavailableException("sandbox: %s, the folder the coding run would work in, %s %s%s, %s".formatted(
                named, how, place.written(), links.isEmpty() ? "" : " (links on the way: " + links + ")", why));
    }

    /**
     * Refuses a coding run {@link #ACP_SANDBOX_KEY} confines whose folder is, holds or is on the way to one of JClaw's own: a
     * folder its program runs from, which the run could change and JClaw or the operator would then run outside any sandbox,
     * or one hidden from the run. So is one that lies in a folder of its program, by its real path or as it is written (the
     * operator's ruling of 2026-12-27), but for what the agents' workspaces folder there holds (JF-1574). An approved edit of
     * JClaw, which {@link #wrapJclawEdit} starts, is not judged here.
     *
     * @param folder the run's folder, its real path, which need not exist
     * @param named  its path before any link in it was followed
     * @throws SandboxUnavailableException naming the folder, JClaw's own, each link between them and what to change
     */
    private static void refuseFolderOfJclawsOwn(Path folder, Path named) {
        // As named for the links on the way, and by its real path since such a link may lead elsewhere by now.
        var program = Stream.of(OwnFolders.programAsNamed(), OwnFolders.program(), JavaRuntimeService.runtimeFolders())
                .flatMap(List::stream).distinct().map(Way::to).toList();
        var hidden = Stream.concat(SandboxHiddenRoots.confinedAsNamed().stream(), SandboxHiddenRoots.confined().stream())
                .distinct().map(Way::to);
        for (var own : Stream.concat(program.stream(), hidden).toList()) {
            var how = own.heldBy(folder);
            if (how != null) {
                throw folderRefused(named, how, own, "a folder JClaw runs from or keeps its own files in, which a confined run"
                        + " may not change. " + FOLDER_OF_ITS_OWN);
            }
        }
        var workspaces = SandboxHiddenRoots.canonical(WorkspaceFiles.workspaceRoot());
        var paths = Stream.of(folder, named.toAbsolutePath().normalize()).distinct().toList();
        for (var own : program) {
            if (paths.stream().noneMatch(path -> isInProgram(path, own.real(), workspaces))) continue;
            throw folderRefused(named, "lies in", own, "a folder JClaw runs from, which a confined run may not change. Point"
                    + " acp.workdir in Settings, Coding at a folder outside it, or clear it so that the run works in its agent's"
                    + " own coding folder, and start the run again");
        }
    }

    /** Whether {@code path} lies in {@code program}, but not in a {@code workspaces} folder that holds none of it. */
    private static boolean isInProgram(Path path, Path program, Path workspaces) {
        return isIn(path, program) && (!isIn(path, workspaces) || isIn(program, workspaces));
    }

    /**
     * A path as {@code written}, the {@code links} the kernel follows on the way, the folders it has {@code left} again by a
     * {@code ..} in one of their targets, and where it leads, if only by name.
     */
    private record Way(Path written, List<Path> links, List<Path> left, Path real) {

        /** Linux follows 40 links in one path, and macOS 32. */
        private static final int MOST_LINKS = 40;

        /**
         * One name at a time, as the kernel goes: {@link Path#toRealPath} names no link, and fails on one to nowhere. A link or
         * a folder left has the one name Seatbelt matches, whichever a target used for it.
         */
        static Way to(Path path) {
            var written = path.toAbsolutePath().normalize();
            var links = new ArrayList<Path>();
            var left = new ArrayList<Path>();
            var ahead = new ArrayDeque<Path>();
            written.forEach(ahead::add);
            var at = Objects.requireNonNull(written.getRoot());
            while (!ahead.isEmpty()) {
                var name = ahead.removeFirst();
                var above = at.getParent();
                if (name.toString().equals("..")) {
                    if (above == null) continue;
                    var folder = SandboxHiddenRoots.canonical(at);
                    left.add(folder);
                    at = Objects.requireNonNullElse(folder.getParent(), folder);
                    continue;
                }
                var next = at.resolve(name).normalize();
                var target = links.size() < MOST_LINKS ? linkTarget(next) : null;
                if (target == null) {
                    at = next;
                    continue;
                }
                links.add(SandboxHiddenRoots.canonical(at).resolve(name));
                if (target.isAbsolute()) at = Objects.requireNonNull(target.getRoot());
                var names = new ArrayDeque<Path>();
                target.forEach(names::add);
                names.addAll(ahead);
                ahead = names;
            }
            return new Way(written, links, left, at);
        }

        /** What must stay where it is for this path to lead where it does: every folder above these must too. */
        Stream<Path> steps() {
            return Stream.concat(links.stream(), left.stream());
        }

        /** What {@code folder} is to this path, where whoever may change that folder could change what is there, or null. */
        @Nullable String heldBy(Path folder) {
            if (isSame(real, folder)) return "is";
            if (isIn(real, folder) || links.stream().anyMatch(link -> isIn(link, folder))) return "holds";
            return left.stream().anyMatch(step -> isIn(step, folder)) ? "is on the way to" : null;
        }

        private static @Nullable Path linkTarget(Path path) {
            try {
                return Files.readSymbolicLink(path);
            } catch (IOException _) {
                return null;
            }
        }
    }

    /** Whether {@code path} is {@code folder} or lies in it, though neither may exist. */
    private static boolean isIn(Path path, Path folder) {
        return Stream.iterate(path, Objects::nonNull, Path::getParent).anyMatch(p -> isSame(p, folder));
    }

    /** {@link #isIn(Path, Path)} for a {@code folder} that is neither {@code top} nor above it, which saves asking there. */
    private static boolean isIn(Path path, Path folder, Path top) {
        return Stream.iterate(path, p -> p != null && !p.equals(top), Path::getParent).anyMatch(p -> isSame(p, folder));
    }

    /**
     * Whether two paths name one place. The file system says so where both exist, since a folder may have a second path;
     * where one does not, they are the same name in the same folder, in any spelling macOS takes for it.
     */
    private static boolean isSame(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException _) {
            if (a.getNameCount() == 0 || b.getNameCount() == 0) return false;
            var one = a.getFileName();
            var other = b.getFileName();
            return (onLinux() ? one.equals(other) : anySpelling(one).equals(anySpelling(other)))
                    && isSame(Objects.requireNonNull(a.getParent()), Objects.requireNonNull(b.getParent()));
        }
    }

    // Lower case alone keeps some names apart that APFS takes as one, such as a long s and an s.
    private static String anySpelling(Path name) {
        return Normalizer.normalize(name.toString(), Normalizer.Form.NFD).toLowerCase(Locale.ROOT).toUpperCase(Locale.ROOT);
    }

    /**
     * Whether a coding run the operator would approve to edit JClaw's own files would be confined here by
     * {@link #jclawEditLinuxArgv}, which the operator's ruling of 2026-12-08 refuses before asking (JF-832): it has no
     * rule against a {@code .git} made below the checkout, leaves a {@link JclawEditFence#READ_ONLY} entry that does not
     * exist yet writable, and starts no harness installed under the home folder, whose tmpfs hides it (JF-830). False
     * where a test put a stand-in in place of the sandbox ({@link #setCustomAgentOverrideForTest}).
     */
    public static boolean jclawEditOnLinux() {
        return CustomAgentOverride.NONE.equals(CUSTOM_AGENT_OVERRIDE.get()) && onLinux();
    }

    /**
     * Why a coding run that would edit JClaw's own files cannot be confined.
     *
     * @param noSandbox whether no sandbox starts on this host, which Settings › Coding shows too; otherwise one starts,
     *                  and {@code reason} alone says what keeps it from confining this run
     */
    public record JclawEditRefusal(String reason, boolean noSandbox) {}

    /**
     * Why a coding run the operator would approve to edit JClaw's own files could not be confined here, or null when it
     * can: what {@link #wrapJclawEdit} would throw for {@code command}, the harness's, and {@code allowances}, the state
     * its start would open, or {@link JclawEditFence#current} would. The request is refused before the operator is asked
     * then (D18). On macOS it checks the run's folders can be named and made, short of making them.
     */
    public static @Nullable JclawEditRefusal jclawEditUnavailable(List<String> command, List<String> allowances) {
        var override = Objects.requireNonNull(CUSTOM_AGENT_OVERRIDE.get());
        if (override == CustomAgentOverride.PASSTHROUGH) return null;
        if (override.unavailableReason() != null) return new JclawEditRefusal(override.unavailableReason(), true);
        var ready = availability();
        if (!ready.available()) return new JclawEditRefusal(ready.reason(), true);
        var unconfinable = jclawEditUnconfinable(command, allowances, ready.mechanism());
        if (unconfinable == null) return null;
        // The run's own error carries the prefix; a sentence that names the sandbox already does not need it.
        var reason = unconfinable.startsWith("sandbox: ") ? unconfinable.substring("sandbox: ".length()) : unconfinable;
        return new JclawEditRefusal(reason, false);
    }

    /** What keeps {@code mechanism}, which starts here, from confining the run {@link #jclawEditUnavailable} asks about. */
    private static @Nullable String jclawEditUnconfinable(List<String> command, List<String> allowances, String mechanism) {
        try {
            var fence = JclawEditFence.current();
            // A developer's run starts behind the coding-run fence, which opens no allowance.
            var linked = fence.developer() ? null : Allowances.of(allowances, System.getProperty("user.home", ""))
                    .linkedStateRejection(Allowance.writeRoot(fence.checkout().toFile()), fence.hidden());
            if (linked != null) return linked;
            if (mechanism.equals(BWRAP)) {
                confinedRunPids();
                return null;
            }
            var unstartable = assignmentCommandRejection(command);
            if (unstartable != null) return unstartable;
            var folders = macUserFolders();
            var unnameable = macFolderRejection(folders);
            if (unnameable != null) return unnameable;
            for (var folder : List.of(folders.temp(), folders.cache(), folders.user())) {
                if (!Files.isDirectory(folder) || !Files.isWritable(folder)) {
                    return "sandbox: the run's folders could not be made in %s: JClaw cannot write there".formatted(folder);
                }
            }
            return null;
        } catch (SandboxUnavailableException e) {
            return e.getMessage();
        }
    }

    /**
     * Removes the {@link #fenceTmuxFolder} of each JClaw no longer running, all but a socket or a pipe in it, where a
     * tmux server that JClaw's fence started may still listen behind that fence's rules: it stays at its path, with the
     * folders leading to it, for the operator to reach, while every later fence refuses it. A link at such a name is
     * left, and so is whatever it leads to. Commands write in the temp folder while this runs outside the fence, so
     * every step goes through a folder this holds open ({@link #emptyFolder}), never by a path a command could swap a
     * link into.
     */
    private static void removeStaleFenceTmuxFolders(Path temp, long jvmPid) {
        try (var siblings = Files.newDirectoryStream(temp, FENCE_TMUX_PREFIX + "*")) {
            if (!(siblings instanceof SecureDirectoryStream<Path> open)) return;
            for (var entry : siblings) {
                var name = entry.getFileName();
                var matched = FENCE_TMUX_NAME.matcher(name.toString());
                if (!matched.matches()) continue;
                var pid = Long.parseLong(matched.group(1));
                if (pid != jvmPid && ProcessHandle.of(pid).isEmpty()) removeFolder(open, name, FENCE_TMUX_FOLDER_DEPTH);
            }
        } catch (IOException | DirectoryIteratorException _) {
            // A folder left behind costs only its name, and the next JClaw tries again.
        }
    }

    /**
     * Removes all {@code folder} holds but a socket or a pipe: each entry by its name in {@code folder}, which stays
     * open, never following a link, so a folder a fenced command swaps for a link once this opened it leads nowhere
     * outside it (JF-697). Public so a test can make that swap.
     *
     * @param depth how many levels of folders below {@code folder} go; a folder deeper than that stays, with those
     *              holding it
     * @return whether {@code folder} is left empty
     */
    public static boolean emptyFolder(SecureDirectoryStream<Path> folder, int depth) {
        var emptied = true;
        try {
            for (var entry : folder) {
                var name = entry.getFileName();
                var kind = folder.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                        .readAttributes();
                if (kind.isOther()) emptied = false;
                else if (kind.isDirectory()) emptied &= depth > 0 && removeFolder(folder, name, depth);
                else folder.deleteFile(name);
            }
        } catch (IOException | DirectoryIteratorException _) {
            return false;
        }
        return emptied;
    }

    /** Removes the folder {@code name} in {@code parent}, as {@link #emptyFolder} empties it; false where any of it is left. */
    public static boolean removeFolder(SecureDirectoryStream<Path> parent, Path name, int depth) {
        try (var folder = parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
            if (!emptyFolder(folder, depth - 1)) return false;
            parent.deleteDirectory(name);
            return true;
        } catch (IOException | DirectoryIteratorException _) {
            return false;
        }
    }

    /**
     * Wrap a coding run the operator approved to edit JClaw's own files (JF-339) behind its {@link JclawEditFence#strict}
     * fence, never a {@link JclawEditFence#developer} one (D18): the sandbox {@code subagent.acp.sandbox} gives a coding run, with
     * {@code fence.checkout()} as its write root, {@code fence.hidden()} as the folders it hides and
     * {@code fence.readOnly()} kept from writes. So it writes the checkout, the temp folders and {@code allowances}, its
     * harness's own state, keeps the network its model needs, and, as JF-682 and JF-695 confine a coding run, signals
     * no process outside it, attaches only to the JVMs it starts, reaches no local service outside it but the sockets its
     * harness declares, and has LaunchServices start no app. On macOS that is {@link #jclawEditMacosProfile}, with the
     * run's own attach folder made first ({@link #newAttachFolder}); on Linux {@link #jclawEditLinuxArgv}. It fails
     * closed: where no sandbox starts, nothing may be launched. It honors {@link #setCustomAgentOverrideForTest} as
     * {@link #wrapMainFence} does.
     *
     * @throws SandboxUnavailableException with the bare reason when no sandbox can start here
     */
    public static List<String> wrapJclawEdit(List<String> argv, JclawEditFence fence, List<String> allowances) {
        if (fence.developer()) throw new IllegalArgumentException("a developer's fence starts behind wrapCodingRunFence");
        var override = Objects.requireNonNull(CUSTOM_AGENT_OVERRIDE.get());
        if (override == CustomAgentOverride.PASSTHROUGH) return argv;
        if (override.unavailableReason() != null) throw new SandboxUnavailableException(override.unavailableReason());
        var ready = availability();
        if (!ready.available()) throw new SandboxUnavailableException(ready.reason());
        var home = System.getProperty("user.home", "");
        var resolved = Allowances.of(allowances, home);
        var linked = resolved.linkedStateRejection(Allowance.writeRoot(fence.checkout().toFile()), fence.hidden());
        if (linked != null) throw new SandboxUnavailableException(linked);
        if (ready.mechanism().equals(BWRAP)) {
            // The tmpfs over each needs its mount point, and one missing would let the run make it on the host. One
            // whose folder is missing, frontend/.nuxt on a bundle, is left out: nothing outside the run reads it there.
            var ownCopies = new ArrayList<Path>();
            for (var dir : fence.ownCopies()) {
                var parent = dir.getParent();
                if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    Files.createDirectories(dir);
                } catch (IOException e) {
                    throw new SandboxUnavailableException("sandbox: the folder %s could not be made: %s"
                            .formatted(dir, e.getMessage()));
                }
                ownCopies.add(dir);
            }
            var present = new JclawEditFence(fence.checkout(), fence.readOnly(),
                    linuxHiddenRoots(ownSecretFolders(), fence.hidden()), ownCopies);
            return amongItsMounts(jclawEditLinuxArgv(argv, present, resolved.withTrustFolder(), RUNS_AS_ROOT,
                    linuxOwnRuntimeHere(SubprocessEnv.filteredHostEnv().get("PATH")), confinedRunPids()),
                    present.checkout(), present.hidden());
        }
        var unstartable = assignmentCommandRejection(argv);
        if (unstartable != null) throw new SandboxUnavailableException(unstartable);
        var folders = macUserFolders();
        // Checked before the run's folders are made, so a refusal leaves none behind.
        var unnameable = macFolderRejection(folders);
        if (unnameable != null) throw new SandboxUnavailableException(unnameable);
        var attach = newAttachFolder(folders);
        var gradleHome = newJclawEditGradleHome(folders.temp().resolve(attach));
        var profile = jclawEditMacosProfile(fence, resolved, declaredSockets(resolved), folders, attach,
                ProcessHandle.current().pid());
        return sandboxExec(profile + macTrustFolderReadOnly() + macOwnLinksStayInPlace(), attach,
                List.of(GRADLE_USER_HOME_ENV + "=" + gradleHome), argv);
    }

    /** The variable that names Gradle's user home, which the wrapper and Gradle read before any property. */
    public static final String GRADLE_USER_HOME_ENV = "GRADLE_USER_HOME";

    /**
     * Makes an approved self-edit run's Gradle user home in its own temp folder on macOS, and returns it: the run may not
     * write the operator's {@code ~/.gradle}, whose init scripts and build cache the operator's own builds would load,
     * nor the checkout's {@code .gradle/} and {@code build/} ({@link JclawEditFence#ownCopies}). Its
     * {@code gradle.properties} moves the project cache there and turns the daemon off, so no Gradle the run starts
     * outlives its build, and an init script moves every project's build folder there. On Linux the run's home folder is
     * an empty tmpfs of its own already, and {@link #jclawEditLinuxArgv} gives it an empty {@code .gradle/} and
     * {@code build/} of its own instead.
     *
     * @param runFolder the run's {@link #newAttachFolder} in the temp folder, whose path {@link #macFolderRejection}
     *                  passed, so it needs no quoting in either file
     */
    public static Path newJclawEditGradleHome(Path runFolder) {
        var home = runFolder.resolve("gradle");
        try {
            Files.createDirectories(home.resolve("init.d"));
            Files.writeString(home.resolve("gradle.properties"),
                    "org.gradle.projectcachedir=%s/project\norg.gradle.daemon=false\n".formatted(home));
            Files.writeString(home.resolve("init.d/jclaw-run-build-folder.gradle"), """
                    allprojects {
                        layout.buildDirectory.set(new File('%s/build' + (path == ':' ? '' : path.replace(':', '/'))))
                    }
                    """.formatted(home));
        } catch (IOException e) {
            throw new SandboxUnavailableException("sandbox: the run's Gradle folder could not be made in %s: %s"
                    .formatted(runFolder, e.getMessage()));
        }
        return home;
    }

    /**
     * The approved self-edit run's Seatbelt profile, public so a test can pin its text on any host: a coding run's
     * {@link #keyConfinedMacosProfile} around the checkout, its LaunchServices, signal and attach denies included, then
     * {@code fence.unchanged()} kept from writes and hard links, the folders above an entry
     * ({@link JclawEditFence#aboveUnchanged}) from being renamed or removed, and a {@code .git} at any depth in the
     * checkout, in any case, from being made or changed (the operator's ruling of 2026-12-06): git would run the hooks
     * and the configuration of one made in a folder the operator runs git from. A folder holding one that the run moves
     * in from its temp folder is not caught, since Seatbelt checks the paths a rename names and not what they hold.
     *
     * @param attachName the run's {@link #newAttachFolder}
     */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    public static String jclawEditMacosProfile(JclawEditFence fence, List<String> allowances, String home,
                                               List<Path> declaredSockets, MacUserFolders folders, String attachName,
                                               long jvmPid) {
        return jclawEditMacosProfile(fence, Allowances.of(allowances, home), declaredSockets, folders, attachName, jvmPid);
    }

    private static String jclawEditMacosProfile(JclawEditFence fence, Allowances allowances, List<Path> declaredSockets,
                                                MacUserFolders folders, String attachName, long jvmPid) {
        var sb = new StringBuilder(keyConfinedMacosProfile(Allowance.writeRoot(fence.checkout().toFile()), allowances,
                fence.hidden(), false, declaredSockets, folders, attachName, jvmPid, ProgramLock.NONE));
        for (var p : fence.unchanged()) sb.append(rule("deny", "file-write* file-link", p.toString()));
        var above = fence.aboveUnchanged();
        if (!above.isEmpty()) {
            sb.append("(deny file-write-unlink (require-any");
            for (var dir : above) sb.append(" (literal \"").append(escapeSeatbelt(dir.toString())).append("\")");
            sb.append("))\n");
        }
        return sb.append("(deny file-write* file-link (require-all ").append(subpath(fence.checkout().toString()))
                .append(" (regex #\"/\\.[Gg][Ii][Tt](/|$)\")))\n").toString();
    }

    /**
     * The approved self-edit run's bwrap argv, public so a test can pin it on any host: a coding run's
     * {@link #linuxArgv(List, File, List, String, List, boolean, boolean, List, LinuxPids)} around the checkout, in a
     * user namespace, a PID namespace and a session of its own, with runtime folders of its own, and
     * {@code fence.readOnly()} bound read-only over the checkout's writable bind, each folder above an entry
     * ({@link JclawEditFence#aboveUnchanged}) bound onto itself right after it. The kernel renames and removes no mount
     * point, so neither an entry nor a folder holding one can be moved aside. bwrap binds only a path that exists, so one
     * missing stays writable here, where the macOS rule covers it either way; a source checkout tracks
     * {@code .githooks/}, {@code .claude/}, {@code bin/policy-guard.mjs}, {@code bin/jira-release.mjs} and
     * {@code bin/select-tests.mjs}, and a bundle has none of them. Each of {@code fence.ownCopies()} gets an empty tmpfs
     * of the run's own, as a hidden folder does, so the run writes its Gradle state, {@code tmp/} and
     * {@code frontend/.nuxt} there and the checkout's stay as they were; Gradle's user home is in the run's own home
     * tmpfs already. No rule here keeps a {@code .git} from being made below the checkout: a mount covers a path that
     * exists, never a name. Each folder above a hidden one stays in place too ({@link #keepFoldersAboveHiddenOnes}).
     *
     * @param fence      with only the hidden folders that exist and its own copies made: a tmpfs needs its mount
     *                   point
     * @param allowances the harness's own state and the trust folder ({@link Allowances#withTrustFolder})
     */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    public static List<String> jclawEditLinuxArgv(List<String> argv, JclawEditFence fence, List<String> allowances,
                                                  String home, boolean asRoot, List<String> ownRuntime, LinuxPids pids) {
        return jclawEditLinuxArgv(argv, fence, Allowances.of(allowances, home), asRoot, ownRuntime, pids);
    }

    private static List<String> jclawEditLinuxArgv(List<String> argv, JclawEditFence fence, Allowances allowances,
                                                   boolean asRoot, List<String> ownRuntime, LinuxPids pids) {
        var reads = allowances.with(fence.readOnly());
        var emptied = new ArrayList<>(fence.hidden());
        emptied.addAll(fence.ownCopies());
        return inOwnUserNamespace(linuxArgv(argv, Allowance.writeRoot(fence.checkout().toFile()), reads, emptied, false,
                asRoot, ownRuntime, pids, ProgramLock.NONE, mounts -> keepFoldersAboveHiddenOnes(
                        pinFoldersAboveUnchanged(mounts, fence), fence.checkout(), fence.hidden())));
    }

    /**
     * {@code bwrapArgv}, a confined run's, with each folder between {@code writeRoot} and a {@code hidden} one in it kept in
     * place as the fence keeps those above its own ({@link #keptInPlace(List, Path, MainFence, List)}), so the run cannot take
     * the hidden folder from the path the next run hides it at (JF-1610). {@code writeRoot} is a mount point, and the run
     * writes in no folder above it. Each is taken by its path alone, as the folders may change while JClaw looks.
     */
    private static List<String> keepFoldersAboveHiddenOnes(List<String> bwrapArgv, Path writeRoot, List<Path> hidden) {
        var inside = hidden.stream().filter(h -> strictlyBelow(h, writeRoot)).toList();
        var left = foldersAbove(inside).stream()
                .filter(f -> strictlyBelow(f, writeRoot) && hidden.stream().noneMatch(f::startsWith)).toList();
        var out = new ArrayList<>(bwrapArgv);
        for (var root : inside) {
            var above = left.stream().filter(root::startsWith).toList();
            left = left.stream().filter(f -> !above.contains(f)).toList();
            var covered = Collections.lastIndexOfSubList(out, List.of("--tmpfs", root.toString()));
            if (covered >= 0) out.addAll(covered, keptInPlace(above, root));
        }
        return out;
    }

    /**
     * {@code bwrapArgv}, a confined run's, loading {@link MainFenceSignalFilter#mountNamespacesOnly} where {@code writeRoot}
     * holds a {@code hidden} folder: the mounts that keep that folder in place hold only in the namespace bwrap made (JF-1610).
     * It is kept to such a run because a sandbox the run starts itself, as Codex does for each command, needs a namespace too.
     *
     * @throws SandboxUnavailableException where bwrap cannot load it
     */
    private static List<String> amongItsMounts(List<String> bwrapArgv, Path writeRoot, List<Path> hidden) {
        if (hidden.stream().noneMatch(h -> strictlyBelow(h, writeRoot))) return bwrapArgv;
        var bwrap = onJclawPath(BWRAP, System.getenv("PATH"));
        Path filter;
        try {
            filter = MainFenceSignalFilter.mountNamespacesOnly();
        } catch (IOException | IllegalArgumentException e) {
            throw new SandboxUnavailableException(CONFINED_RUN_FILTER_REFUSED.formatted(e.getMessage()));
        }
        requireFilterLoads(bwrap, filter, CONFINED_RUN_FILTER_REFUSED);
        return withSignalFilter(bwrapArgv, bwrap, filter);
    }

    private static final String CONFINED_RUN_FILTER_REFUSED =
            "'" + BWRAP + "' cannot load the filter that keeps a confined run in its sandbox: %s";

    /** {@code bwrapArgv} with each folder above an entry of {@code fence} bound onto itself right after the checkout's bind. */
    private static List<String> pinFoldersAboveUnchanged(List<String> bwrapArgv, JclawEditFence fence) {
        var checkout = fence.checkout().toString();
        var after = Collections.indexOfSubList(bwrapArgv, List.of("--bind", checkout, checkout));
        if (after < 0) return bwrapArgv;
        var out = new ArrayList<>(bwrapArgv);
        out.addAll(after + 3, fence.aboveUnchanged().stream().map(Path::toString)
                .flatMap(dir -> Stream.of("--bind-try", dir, dir)).toList());
        return out;
    }

    /**
     * Wrap a script's interpreter run (JF-380). It is confined for every agent, the Main Agent's included, and
     * whatever {@link #SHELL_SANDBOX_KEY} and {@link #SHELL_NETWORK_KEY} say, because a script reaches the world
     * only through JClaw's tools: no network, writes only to {@code scratch} and {@code /dev/null} (and on Linux to
     * the rest of bwrap's own {@code /dev} and the run's own tmpfs mounts), and of {@code $HOME} and JClaw's hidden
     * folders it reads only {@code scratch} and {@code interpreter}, the interpreter's own version folder. On macOS
     * that is {@link #scriptMacosProfile}; on Linux {@link #scriptLinuxArgv}. The
     * {@link #setCustomAgentOverrideForTest} override applies here as it does to a custom agent's run, once the
     * folders have passed.
     *
     * @throws SandboxUnavailableException with the bare reason when no sandbox can start here, or when either
     *         folder would open what the sandbox hides ({@link #scriptFolderRejection}); nothing may be started then
     */
    public static List<String> wrapScript(List<String> argv, Path scratch, Path interpreter) {
        var home = System.getProperty("user.home", "");
        if (home.isBlank()) throw new SandboxUnavailableException("the home folder (user.home) is not set");
        var hidden = SandboxHiddenRoots.confined();
        var root = SandboxHiddenRoots.canonical(scratch);
        var interpreterDir = SandboxHiddenRoots.canonical(interpreter);
        for (var rejected : new String[] {scriptFolderRejection("scratch folder", root, home, hidden),
                scriptFolderRejection("interpreter folder", interpreterDir, home, hidden)}) {
            if (rejected != null) throw new SandboxUnavailableException(rejected);
        }
        var override = Objects.requireNonNull(CUSTOM_AGENT_OVERRIDE.get());
        if (override == CustomAgentOverride.PASSTHROUGH) return argv;
        if (override.unavailableReason() != null) throw new SandboxUnavailableException(override.unavailableReason());
        var ready = availability();
        if (!ready.available()) throw new SandboxUnavailableException(ready.reason());
        if (ready.mechanism().equals(BWRAP)) {
            return scriptLinuxArgv(argv, root, interpreterDir, home,
                    linuxHiddenRoots(ownSecretFolders(), hidden), RUNS_AS_ROOT,
                    linuxOwnRuntime(linuxRuntimeDirs(), null, null), confinedRunPids());
        }
        var out = new ArrayList<String>(List.of(SANDBOX_EXEC, "-p", scriptMacosProfile(root, interpreterDir, home, hidden)));
        out.addAll(argv);
        return List.copyOf(out);
    }

    /**
     * Why {@code dir} cannot be a script's scratch or interpreter folder, or null when it can. Reopening a folder
     * that holds {@code $HOME} or one of JClaw's {@code hidden} folders, or that holds or lies in a secret folder
     * of {@code $HOME}, would show the script what the rest of its sandbox hides: on Linux a bind after the
     * {@code $HOME} tmpfs brings the whole of it back.
     */
    public static @Nullable String scriptFolderRejection(String what, Path dir, String home, List<Path> hidden) {
        if (!dir.isAbsolute()) return "the %s %s is not an absolute path".formatted(what, dir);
        var homePath = SandboxHiddenRoots.canonical(home);
        if (homePath.startsWith(dir)) return "the %s %s holds the home folder".formatted(what, dir);
        var held = hidden.stream().filter(root -> root.startsWith(dir)).findFirst().orElse(null);
        if (held != null) return "the %s %s holds %s, which a script never reads".formatted(what, dir, held);
        for (var s : DENY_READ_HOME) {
            var secret = homePath.resolve(s);
            if (dir.startsWith(secret) || secret.startsWith(dir)) {
                return "the %s %s is or holds %s, which a script never reads".formatted(what, dir, secret);
            }
        }
        return null;
    }

    /**
     * A script's Seatbelt profile, public so a test can pin its text on any host. Rules take effect as
     * {@link #macosProfile(File, List, String, List, boolean, List)} says: the network and every write go,
     * {@code scratch} gets its writes back and {@link #MAC_ALLOW_DEV_NULL} follows, {@code $HOME} is hidden but for
     * {@code scratch} and {@code interpreter}, JClaw's hidden folders go after that, either folder lying beneath one
     * is reopened, {@code interpreter} for reading only, with the metadata of the folders above it, and the secret
     * folders of {@code $HOME} come last.
     * A custom agent's socket and JVM attach rules are left out: {@code (deny network*)} refuses every socket, and
     * the run writes to no shared temp folder from which one could be moved.
     */
    public static String scriptMacosProfile(Path scratch, Path interpreter, String home, List<Path> hidden) {
        var sb = new StringBuilder("(version 1)\n(allow default)\n(deny network*)\n").append(rule("deny", MAC_ANY_CHANGE, "/"));
        sb.append(writeAllow(scratch.toString())).append(MAC_ALLOW_DEV_NULL);
        var metadata = appendHiddenHome(sb, scratch.toString(), home, List.of(interpreter.toString()));
        for (var root : hidden) {
            sb.append(rule("deny", "file-read* file-write*", root.toString()));
        }
        var scratchBeneath = SandboxHiddenRoots.beneath(scratch.toString(), hidden);
        if (scratchBeneath != null) {
            sb.append(rule("allow", "file-read* file-write*", scratchBeneath.toString()));
            appendHiddenAncestorsMetadata(sb, scratchBeneath, hidden, metadata);
        }
        var interpreterBeneath = SandboxHiddenRoots.beneath(interpreter.toString(), hidden);
        if (interpreterBeneath != null) {
            sb.append(rule("allow", "file-read*", interpreterBeneath.toString()));
            appendHiddenAncestorsMetadata(sb, interpreterBeneath, hidden, metadata);
        }
        for (var s : DENY_READ_HOME) {
            sb.append(rule("deny", "file-read*", absHome(home, s)));
        }
        return sb.append(macFoldersAboveStayUncloned(withHomeSecrets(hidden, home))).append(MAC_DENY_LAUNCH_SERVICES)
                .append(MAC_DENY_SIGNALS_OUTSIDE).toString();
    }

    /**
     * A script's bwrap argv, public so a test can pin it on any host: {@link #linuxArgv} with the network
     * unshared, {@code scratch} the one read-write bind and {@code interpreter} bound read-only, after its hidden
     * folder's tmpfs when it lies beneath one, in a user namespace of its own and the {@code pids} namespace and
     * session a confined run gets. Its {@code /tmp}, {@code $HOME} and the hidden folders are empty tmpfs
     * mounts of the run's own, which nothing outside it sees and which go with it.
     */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    public static List<String> scriptLinuxArgv(List<String> argv, Path scratch, Path interpreter, String home,
                                               List<Path> hidden, boolean asRoot, List<String> ownRuntime,
                                               LinuxPids pids) {
        return inOwnUserNamespace(linuxArgv(argv, scratch.toFile(), List.of(interpreter.toString()), home, hidden,
                true, asRoot, ownRuntime, pids));
    }

    /**
     * The Main Agent's Seatbelt profile, public so a test can pin its text. Rules take effect as
     * {@link #macosProfile(File, List, String, List, boolean, List)} says: the program files lose their writes, the
     * workspaces get them back, the secret folders lose everything after that, a readable path inside one gets its
     * reads back, and a folder of the process's own inside one its reads and writes. The workspaces folder and every
     * folder above one of these then stay where the rules name them ({@link #macStayInPlace}, JF-1574).
     *
     * <p>Then, after every grant so that none reopens them, the folders where a tmux server and a screen session
     * started outside take a command to run outside the fence ({@link #MAC_DENY_SAME_USER_SERVICES}), the tmux folders
     * of other fences ({@link #macDenyOtherFenceFolders}), LaunchServices, which starts an app outside it for
     * whoever asks ({@code open}; the operator's ruling, JF-697), unless {@link MainFence#launchServices} leaves it
     * open for a stdio MCP server the operator lets open apps (JF-718), and every Apple Event
     * ({@link #MAC_DENY_APPLE_EVENTS}), that server's included.
     *
     * <p>macOS runs no setuid program inside a sandbox (measured: {@code ps}, {@code top}, {@code sudo},
     * {@code crontab}, {@code su} and {@code traceroute} all fail with EPERM under a bare {@code (allow default)}), so
     * the two read-only process viewers run outside it. The last rule refuses JClaw's own attach socket, by its pid,
     * for connecting, renaming and linking, as {@link #MAC_DENY_JVM_ATTACH} does for every JVM in a custom agent's
     * run: {@code jcmd} against JClaw would otherwise read from memory what the fence hides on disk.
     *
     * @param tmuxFolder the command's own {@link #fenceTmuxFolder}, or null where it has none
     */
    public static String mainFenceMacosProfile(MainFence fence, @Nullable Path tmuxFolder) {
        var sb = new StringBuilder("(version 1)\n(allow default)\n");
        for (var p : fence.readOnly()) sb.append(rule("deny", MAC_ANY_CHANGE, p.toString()));
        sb.append(rule("allow", MAC_ANY_CHANGE, fence.writable().toString()));
        for (var p : fence.hidden()) sb.append(rule("deny", "file-read* " + MAC_ANY_CHANGE, p.toString()));
        for (var p : fence.readable()) {
            var reopened = SandboxHiddenRoots.beneath(p.toString(), fence.hidden());
            if (reopened != null) sb.append(rule("allow", "file-read*", reopened.toString()));
        }
        for (var p : fence.ownFolders()) {
            var reopened = SandboxHiddenRoots.beneath(p.toString(), fence.hidden());
            if (reopened == null) continue;
            // BSD mkdir -p stats each folder on the way down and stops at one it cannot (measured): the folders above
            // give their metadata, never their listing.
            for (var above = reopened.getParent(); above != null && fence.hidden().stream().anyMatch(above::startsWith);
                 above = above.getParent()) {
                sb.append("(allow file-read-metadata (literal \"").append(escapeSeatbelt(above.toString())).append("\"))\n");
            }
            sb.append(rule("allow", "file-read* file-write*", reopened.toString()));
        }
        sb.append(macFoldersAboveStayUncloned(fence.hidden()));
        sb.append(macStayInPlace(List.of(fence.writable()),
                Stream.concat(fence.readOnly().stream(), fence.hidden().stream()).toList()));
        sb.append(macProgramLock(fence.programs()));
        sb.append(MAC_DENY_SAME_USER_SERVICES).append(macDenyOtherFenceFolders(tmuxFolder));
        if (!fence.launchServices()) sb.append(MAC_DENY_LAUNCH_SERVICES);
        sb.append(MAC_DENY_APPLE_EVENTS);
        return sb.append(macOutsideSandbox(MAC_SETUID_VIEWERS)).append(macDenyOwnJvmAttach(fence.jvmPid())).toString();
    }

    /** The rules that start each of {@code programs}, and so all it starts, with no sandbox. */
    private static String macOutsideSandbox(List<String> programs) {
        return programs.stream().map("(allow process-exec (literal \"%s\") (with no-sandbox))\n"::formatted)
                .collect(Collectors.joining());
    }

    /**
     * A {@link ProgramLock} in Seatbelt rules, after the workspaces' write grant so they hold inside it. A locked path
     * refuses every write and a hard link to what it holds, since a link elsewhere writes the same file; Seatbelt matches
     * the canonical path, so a case variant, a symbolic link and a clone are refused too (measured on macOS 27.2.1). It
     * matches by path, so a pinned folder may be neither renamed nor removed, which would carry a locked path out from
     * under its rule, nor made where it is missing, which would let a link of the process's own stand at its name.
     */
    private static String macProgramLock(ProgramLock lock) {
        var sb = new StringBuilder();
        for (var l : lock.locked()) sb.append(rule("deny", MAC_ANY_CHANGE + " file-link", l.path().toString()));
        for (var p : lock.pinned()) sb.append(macStaysInPlace(p));
        return sb.toString();
    }

    /**
     * The rule that keeps {@code path} where other rules name it, since Seatbelt matches by path: nothing there is renamed,
     * exchanged, removed, covered by a mount, or made while it is missing. What a folder there holds may still change, and
     * so may the letter case or Unicode form of its name, in any of which Seatbelt still matches it (measured on macOS 27.3).
     */
    private static String macStaysInPlace(Path path) {
        return "(deny file-write-create file-write-unlink file-mount (literal \"" + escapeSeatbelt(path.toString()) + "\"))\n";
    }

    /** {@link #macStaysInPlace} for each of {@code places}, and for each folder above one of them or of {@code named}, once. */
    private static String macStayInPlace(List<Path> places, List<Path> named) {
        var stay = withFoldersAbove(places);
        stay.addAll(foldersAbove(named));
        return stay.stream().map(HarnessSandbox::macStaysInPlace).collect(Collectors.joining());
    }

    /**
     * {@link #macStayInPlace} for each link JClaw follows to the shared skills or to a folder of its own that a sandbox hides
     * or keeps unchanged, and for each folder such a link's target goes into and out of again. JClaw's next start follows each
     * again ({@link OwnFolders}).
     */
    private static String macOwnLinksStayInPlace() {
        return macStayInPlace(OwnFolders.allAsNamed().stream().flatMap(path -> Way.to(path).steps()).toList(), List.of());
    }

    /**
     * Every {@link #fenceTmuxFolder} but {@code own}, refused as {@link #MAC_DENY_SAME_USER_SERVICES} refuses tmux's
     * default folder. One rule that grants nothing, so {@code own} keeps whatever the rules before it say, which matters
     * since the command may have linked the temp folder anywhere before the wrap resolved it. Inside {@code own} a
     * folder of that name is refused too: a command can move the temp folder aside, have the next wrap make
     * {@code own} afresh, and move the old temp folder, an earlier JClaw's folder in it, inside.
     */
    private static String macDenyOtherFenceFolders(@Nullable Path own) {
        var which = own == null ? MAC_ANY_FENCE_FOLDER : "(require-all " + MAC_ANY_FENCE_FOLDER + " (require-any (require-not "
                + subpath(own.toString()) + ") " + MAC_FENCE_FOLDER_IN_FENCE_FOLDER + "))";
        return "(deny " + MAC_SERVICE_FOLDER_OPS + " " + which + ")\n";
    }

    /**
     * The Main Agent's bwrap argv, public so a test can pin its order. bwrap applies mounts in argument order: the
     * whole filesystem as it is, each folder above a cookie file that the command could rename bound over itself
     * before anything can be mounted beneath it, the same-user services' folders emptied over it, the program files
     * read-only, the workspaces writable inside them, a tmpfs over each secret folder, each of these after what keeps
     * the folders above it in place ({@link #keptInPlace}), a readable path bound back read-only over its tmpfs and a
     * folder of the process's own writable, and {@code /dev/null} over each cookie file and JClaw's attach socket last,
     * where no bind of a folder above one can bring it back. The run has a user namespace of its own whoever starts it,
     * in which the kernel refuses {@code /proc/<pid>/root} and {@code /proc/<pid>/cwd} of every process outside, the
     * other way to the host's {@code /tmp}; a root bwrap's commands have no capabilities in it, so no real root either.
     *
     * <p>Where JClaw runs as root in a container the filesystem comes read-only and the folders of
     * {@link MainFence#openAsRoot} are bound back over it, ahead of all of these (JF-1664). What a lock holds and what
     * {@code renamable} names in the system then needs no mount.
     *
     * <p>A {@link ProgramLock}'s pinned folders are bound onto themselves, since the kernel renames and removes no mount
     * point: right after the root bind, or for one in the workspaces right after theirs, in one run with the folders
     * above the cookies, each ahead of those inside it, as a later bind of a folder above one would hide it; each must
     * be there already ({@link #makeMissingPinnedFolders}). A sealed one is bound read-only there, with each folder in it
     * bound back writable right after ({@link SealedFolder}). Its locked paths are bound read-only, one outside the
     * workspaces right after the pins there, so the services' folders are emptied over it, and one in the workspaces
     * after the readable paths, before the cookies and the attach socket: a missing file as {@code /dev/null}, and a
     * missing folder as an empty read-only tmpfs, since bwrap resolves every bind's source before it makes anything
     * (measured on bubblewrap 0.11.1).
     *
     * @param attachSocket   JClaw's attach socket, with a listener holding it ({@link OwnAttachListener#own()}), or
     *                       null when this JVM has none: over a missing path bwrap would leave an empty file in the
     *                       shared {@code /tmp}
     * @param serviceMounts  {@link #mainFenceServiceMounts}, before the fence's own binds, so a JClaw folder beneath
     *                       one is bound back, and after what the lock binds outside the workspaces
     * @param displayCookies {@link #displayCookies}, files that exist, as for {@code attachSocket}
     * @param renamable      {@link #foldersKeptInPlace} for the same cookies, fence, socket and service mounts
     */
    public static List<String> mainFenceLinuxArgv(List<String> argv, MainFence fence, @Nullable Path attachSocket,
                                                  boolean asRoot, List<String> serviceMounts, List<Path> displayCookies,
                                                  List<Path> renamable) {
        var emptied = emptiedBy(serviceMounts);
        // A bind from the host over a folder in the read-only system would open it again, and bwrap can make nothing there.
        var movable = renamable.stream().filter(f -> !fence.keepsAsSystem(f)).toList();
        var programs = fence.programs().keeping(p -> !fence.keepsAsSystem(p), p -> !fence.keepsAsSystem(p));
        var boundOverThemselves = movable.stream().filter(f -> fence.viewPointBelow(f, emptied) == null).toList();
        var out = new ArrayList<String>(List.of(BWRAP));
        if (asRoot) out.addAll(ROOT_FLAGS);
        out.addAll(List.of(fence.openAsRoot().isEmpty() ? "--dev-bind" : "--ro-bind", "/", "/"));
        fence.openAsRoot().forEach(open -> out.addAll(pinned(open)));
        refuseUnusableSeals(programs);
        pinOutermostFirst(out, boundOverThemselves, programs, p -> !p.startsWith(fence.writable()));
        lock(out, programs, p -> !p.startsWith(fence.writable()));
        // After the lock's binds, so each folder emptied here is empty whatever the lock binds in it or above it.
        out.addAll(emptied.stream().flatMap(p -> keptInPlace(movable, p, fence, emptied).stream()).toList());
        out.addAll(serviceMounts);
        for (var p : fence.readOnly()) {
            out.addAll(keptInPlace(movable, p, fence, emptied));
            out.addAll(List.of("--ro-bind-try", p.toString(), p.toString()));
        }
        out.addAll(keptInPlace(movable, fence.writable(), fence, emptied));
        out.addAll(List.of("--bind", fence.writable().toString(), fence.writable().toString()));
        // That bind comes from the host, where no folder is pinned. A read-only one needs no pin: no rename works there.
        pinOutermostFirst(out,
                boundOverThemselves.stream().filter(f -> f.startsWith(fence.writable()) && !f.equals(fence.writable()))
                        .toList(), programs, p -> p.startsWith(fence.writable()));
        for (var p : fence.hidden()) {
            out.addAll(keptInPlace(movable, p, fence, emptied));
            out.addAll(List.of("--tmpfs", p.toString()));
        }
        for (var p : fence.readable()) {
            var reopened = SandboxHiddenRoots.beneath(p.toString(), fence.hidden());
            if (reopened != null) out.addAll(List.of("--ro-bind", reopened.toString(), reopened.toString()));
        }
        for (var p : fence.ownFolders()) {
            var reopened = SandboxHiddenRoots.beneath(p.toString(), fence.hidden());
            if (reopened != null) out.addAll(List.of("--bind", reopened.toString(), reopened.toString()));
        }
        lock(out, programs, p -> p.startsWith(fence.writable()));
        out.addAll(displayCookies.stream().flatMap(c -> Stream.of("--ro-bind", "/dev/null", c.toString())).toList());
        if (attachSocket != null) out.addAll(List.of("--ro-bind", "/dev/null", attachSocket.toString()));
        // The other folders bound here, and those kept in place above them, are mount points in every fence: a command
        // behind one renames none of them.
        if (!boundOverThemselves.isEmpty() || programs.binds()) {
            out.addAll(LockedMountCheck.ahead(out, programs, serviceMounts));
        }
        out.addAll(argv);
        return inOwnUserNamespace(out);
    }

    /**
     * Keeps in place each of {@code folders} whose view goes in {@code at}, a folder below it that the fence mounts
     * something over next ({@link MainFence#viewPointBelow}): the kernel renames no folder something is mounted on
     * anywhere in the command's mount namespace, by whichever path (EBUSY), and {@link MainFenceSignalFilter} refuses the
     * command another namespace. So {@code at} shows the folder's parent once more, an empty folder goes over the folder
     * there, and another over the whole view. Bound over itself where the command sees it, as {@link #pinned} does, the
     * folder would be a mount of its own, and no file would move or link between it and the folder above (EXDEV; both
     * measured on Linux 7.0).
     */
    private static List<String> keptInPlace(List<Path> folders, Path at, MainFence fence, List<Path> emptied) {
        return keptInPlace(folders.stream().filter(f -> at.equals(fence.viewPointBelow(f, emptied))).toList(), at);
    }

    /** {@link #keptInPlace(List, Path, MainFence, List)} for {@code folders} whose view goes in {@code at}, all of them. */
    private static List<String> keptInPlace(List<Path> folders, Path at) {
        var out = folders.stream()
                .flatMap(folder -> Stream.of("--ro-bind", Objects.requireNonNull(folder.getParent()).toString(),
                        at.toString(), "--tmpfs", at.resolve(folder.getFileName()).toString()))
                .collect(Collectors.toCollection(ArrayList::new));
        if (!out.isEmpty()) out.addAll(List.of("--tmpfs", at.toString()));
        return out;
    }

    /** Binds each path {@code programs} locks that is {@code among} those wanted here ({@link #lockedMount}). */
    private static void lock(List<String> out, ProgramLock programs, Predicate<Path> among) {
        for (var l : programs.locked()) if (among.test(l.path())) out.addAll(lockedMount(l));
    }

    /**
     * Each of {@code folders}, such as those above a cookie, bound over itself ({@link #pinned}) in the order given, and
     * each folder {@code programs} pins that is {@code among} those wanted here bound onto itself, so the process can
     * neither rename nor remove it, ahead of the first of {@code folders} deeper than it: a bind from the host over a
     * folder would undo the bind of one below it. Both come outermost first.
     */
    private static void pinOutermostFirst(List<String> out, List<Path> folders, ProgramLock programs,
                                          Predicate<Path> among) {
        var programFolders = programs.pinned().stream().filter(among).toList();
        var next = 0;
        for (var folder : folders) {
            while (next < programFolders.size() && programFolders.get(next).getNameCount() < folder.getNameCount()) {
                out.addAll(programPin(programFolders.get(next++), programs));
            }
            out.addAll(pinned(folder));
        }
        while (next < programFolders.size()) out.addAll(programPin(programFolders.get(next++), programs));
    }

    /** {@code folder}, which {@code lock} pins, bound onto itself: read-only where the lock seals it ({@link SealedFolder}). */
    private static List<String> programPin(Path folder, ProgramLock lock) {
        var path = folder.toString();
        var sealed = lock.sealed().stream().filter(s -> s.folder().equals(folder)).findFirst();
        if (sealed.isEmpty()) return List.of("--bind", path, path);
        return Stream.concat(Stream.of("--ro-bind", path, path), sealed.orElseThrow().subfolders().stream()
                .flatMap(inside -> Stream.of("--bind", inside.toString(), inside.toString()))).toList();
    }

    /**
     * The most folders a lock's sealed folders may hold together: bwrap reads its whole mount table again for each it
     * binds, so 300 have a command start in 0.7 s and 1000 in 4.8 s (dev image), and it takes 9000 arguments in all.
     * Public so a test can pin both sides of it.
     */
    public static final int MAX_FOLDERS_IN_SEALED = 300;

    /**
     * @throws ProgramLockException naming a sealed folder JClaw may not list, whose folders nothing would bind back
     *         writable, or the one that holds the most, where they hold too many
     */
    private static void refuseUnusableSeals(ProgramLock lock) {
        for (var sealed : lock.sealed()) {
            var folder = sealed.folder();
            if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) && !Files.isReadable(folder)) {
                throw LockedMountCheck.unlistable(folder);
            }
        }
        var held = lock.sealed().stream().mapToInt(s -> s.subfolders().size()).sum();
        if (held <= MAX_FOLDERS_IN_SEALED) return;
        var most = Collections.max(lock.sealed(), Comparator.comparingInt(s -> s.subfolders().size()));
        throw new ProgramLockException(("the sandbox cannot protect %s, a read-only folder a loosened MCP server"
                + " starts through: it holds %d folders, and the sandbox can keep %d writable in all. Make it writable"
                + " (chmod u+w), and JClaw protects the server without it").formatted(most.folder(),
                most.subfolders().size(), MAX_FOLDERS_IN_SEALED));
    }

    /**
     * Makes each folder {@code lock} pins that is not there yet, empty, for {@link #mainFenceLinuxArgv} or a confined
     * run's {@link #linuxArgv} to bind onto itself. bwrap resolves every bind's source before it makes anything, so it
     * refuses a missing one even after a {@code --dir}; a {@code --bind-try} would skip it, and a fenced command then
     * renamed the folder bwrap made for the locked path inside and wrote that path afresh where it was (both measured
     * on bubblewrap 0.11.1). Shallowest first, as the pins come, so each folder's parent is there by its turn.
     *
     * @throws ProgramLockException naming the folder where one cannot be made
     */
    private static void makeMissingPinnedFolders(ProgramLock lock) {
        for (var folder : lock.pinned()) {
            if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                Files.createDirectory(folder);
            } catch (FileAlreadyExistsException e) {
                // Another fenced start made it meanwhile; a link or file there is no folder a bind keeps in place.
                if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) throw pinnedFolderRefusal(folder, e);
            } catch (IOException e) {
                throw pinnedFolderRefusal(folder, e);
            }
        }
    }

    private static ProgramLockException pinnedFolderRefusal(Path folder, IOException e) {
        return new ProgramLockException(("the sandbox cannot make %s, a folder it keeps in place above a"
                + " loosened MCP server's program: %s. Make that folder, or let JClaw's user make it").formatted(folder, e));
    }

    /**
     * The folders above each of {@code cookies} that a command running as {@code uid}, JClaw's, could rename, outermost
     * first, since a bind from the host over a folder would undo the bind of one below it; public so a test can pin
     * it. {@link #mainFenceLinuxArgv} binds each over itself, unless a folder the fence mounts over lies below it
     * ({@link #keptInPlace}), and inside the fence the kernel refuses to rename a mount point (EBUSY). Unbound, a fenced
     * command renamed {@code xvfb-run}'s folder in {@code /tmp}, which took the cookie away from the name the next fence
     * finds, so that fence covered nothing (JF-782, both measured). A folder can be renamed only where its parent may be
     * written to, or is {@code uid}'s and so can be made writable. No other is bound: the kernel moves no file from one
     * mount to another, even on one filesystem, and with {@code /tmp} bound for a cookie in a folder of its own there, a
     * fenced move from {@code /tmp} to {@code /var/tmp} failed with EXDEV (measured).
     */
    public static List<Path> renamableFolders(List<Path> cookies, long uid) {
        var out = new LinkedHashSet<Path>();
        for (var cookie : cookies) {
            for (var folder = cookie.getParent(); folder != null; folder = folder.getParent()) {
                var parent = folder.getParent();
                if (parent != null && mayWrite(parent, uid)) out.add(folder);
            }
        }
        return out.stream().sorted(Comparator.comparingInt(Path::getNameCount)).toList();
    }

    /**
     * {@link #couldWrite}, and true of a folder JClaw cannot look at. The look that reads the owner tells that too, as the
     * folder may change between two.
     */
    private static boolean mayWrite(Path folder, long uid) {
        try {
            return Files.isWritable(folder) || ((Number) Files.getAttribute(folder, "unix:uid")).longValue() == uid;
        } catch (NoSuchFileException _) {
            return false;
        } catch (IOException _) {
            return true;
        }
    }

    /**
     * The folders {@link #mainFenceLinuxArgv} keeps in place, outermost first: the {@link #renamableFolders} of
     * {@code cookies}, and those of all else the fence covers by its path, which the next fence is built on (JF-1572),
     * less the ones no command behind it could rename. That is each folder {@code fence} protects, each one
     * {@code serviceMounts} empties, and {@code attachSocket}: the last two lie in {@code /tmp} and {@code /run}, which
     * only root could rename. Public so a test can pin it.
     */
    public static List<Path> foldersKeptInPlace(List<Path> cookies, MainFence fence, @Nullable Path attachSocket,
                                                List<String> serviceMounts, long uid) {
        var covered = new ArrayList<>(fence.mountedOver().toList());
        covered.addAll(emptiedBy(serviceMounts));
        if (attachSocket != null) covered.add(attachSocket);
        var aboveThem = renamableFolders(covered, uid).stream().filter(fence::leavesRenamable);
        return Stream.concat(renamableFolders(cookies, uid).stream(), aboveThem).distinct()
                .sorted(Comparator.comparingInt(Path::getNameCount)).toList();
    }

    /** The folders {@code serviceMounts} puts an empty one over, each at its real path. */
    private static List<Path> emptiedBy(List<String> serviceMounts) {
        return IntStream.range(1, serviceMounts.size()).filter(i -> serviceMounts.get(i - 1).equals("--tmpfs"))
                .mapToObj(i -> SandboxHiddenRoots.canonical(serviceMounts.get(i))).toList();
    }

    /**
     * Whether a process running as {@code uid} writes {@code folder}, or could once it made it writable: a folder's mode
     * holds nothing against its owner, and a command behind the Main Agent's fence, or confined to a workspace the folder
     * is in, ran {@code chmod u+w} on one at mode 0555 and then wrote in it (JF-829, measured on macOS 27.3 and in the
     * dev image). True on a file system mounted read-only too, where nobody can: on Linux {@code FileStore.isReadOnly}
     * answers for the outermost folder on the same device, and said read-only of a folder mounted writable inside a
     * read-only one, where that {@code chmod} worked (measured in the dev image).
     */
    public static boolean couldWrite(Path folder, long uid) {
        return Files.isWritable(folder) || ownedBy(folder.toString(), uid);
    }

    /**
     * {@code folder} bound over itself as the root bind binds it, devices and all, so only its being a mount point
     * changes. {@code -try}, since its owner may remove it between the scan and the mount.
     */
    private static List<String> pinned(Path folder) {
        return List.of("--dev-bind-try", folder.toString(), folder.toString());
    }

    /**
     * {@code bwrapArgv} loading the seccomp program in {@code filter} ({@link MainFenceSignalFilter}); public so a test
     * can pin it. bwrap reads a program only from an open descriptor, which a JVM cannot hand its child, so a shell
     * opens the file and becomes {@code bwrap}, named by its path since the shell would look a bare name up in the
     * {@code PATH} the model sets for the command. The shell takes no option: busybox ash, {@code /bin/sh} on Alpine,
     * refuses {@code -p} ("illegal option -p"), so what the model could change there is kept from it by
     * {@link #withStartVariablesInside} instead. bwrap closes the descriptor before the command starts.
     */
    public static List<String> withSignalFilter(List<String> bwrapArgv, Path bwrap, Path filter) {
        var out = new ArrayList<String>(SIGNAL_FILTER_SHELL);
        out.addAll(List.of(filter.toString(), bwrap.toString(), "--seccomp", "9"));
        out.addAll(bwrapArgv.subList(1, bwrapArgv.size()));
        return List.copyOf(out);
    }

    /**
     * The variables bash's {@code -p} has it ignore, beside the functions in {@code BASH_FUNC_*}, and {@code PS4},
     * whose command substitutions bash runs once {@code SHELLOPTS} turns tracing on (measured: the model's pair ran a
     * command in bash as {@code /bin/sh}, outside the fence).
     */
    private static final Set<String> SHELL_START_VARIABLES = Set.of(
            "BASHOPTS", "BASH_ENV", "CDPATH", "ENV", "GLOBIGNORE", "PS4", "SHELLOPTS");

    private static final String BASH_FUNCTION_PREFIX = "BASH_FUNC_";

    /** What sets the command's variables inside a sandbox, coreutils' or busybox's, both of which take {@code -u}. */
    private static final String INSIDE_ENV = "/usr/bin/env";

    /**
     * {@code command} as it starts inside a Linux sandbox, the fence or a confined run's, with the environment the
     * processes outside it start with; public so a test can pin both. The sandbox's first steps, the fence's shell and a
     * bwrap that is not setuid, run outside every sandbox, where the model's
     * {@linkplain SubprocessEnv#isLoaderVariable loader variables} would load the model's code (measured with
     * {@code LD_PRELOAD}, in the fence's shell and in a confined run's bwrap, JF-707) and a
     * {@linkplain #SHELL_START_VARIABLES shell's start variables} would run it. There each keeps JClaw's own value from
     * {@code jclawEnvironment}, and {@code env} starts the command with every one of them its {@code environment} holds,
     * and without those of JClaw's it does not. Inside, not with bwrap's {@code --setenv}: a setuid bwrap's loader drops
     * the loader variables from bwrap's own environment, which would lose a value the command shares with JClaw
     * (measured), and {@code --setenv} would put the model's {@code GCONV_PATH} back into the setuid bwrap, from which
     * glibc loads code should bwrap convert a character set (inferred). Only these names go on the argv, which every
     * user on the host can read; every other variable, a credential's included, stays in the environment. A command
     * with none of them starts as it is.
     *
     * @param environment      the command's whole environment
     * @param jclawEnvironment {@link SubprocessEnv#filteredHostEnv()}, whose values of these names are JClaw's own
     */
    public static FencedStart withStartVariablesInside(List<String> command, Map<String, String> environment,
                                                       Map<String, String> jclawEnvironment) {
        return startVariablesInside(command, environment, jclawEnvironment, _ -> false);
    }

    /**
     * As {@link #withStartVariablesInside(List, Map, Map)}, with {@code landlock}'s step first, ahead of {@code env},
     * unless null (JF-793). What its helper {@linkplain MainFenceLandlock.Helper#reads reads} would run or change the
     * step before its scopes hold, so the step starts with none of it, JClaw's own values included, and the command
     * gets its values from {@code env}.
     */
    public static FencedStart withStartVariablesInside(List<String> command, Map<String, String> environment,
                                                       Map<String, String> jclawEnvironment,
                                                       MainFenceLandlock.@Nullable Step landlock) {
        if (landlock == null) return withStartVariablesInside(command, environment, jclawEnvironment);
        var inside = startVariablesInside(command, environment, jclawEnvironment, landlock.helper()::reads);
        var outside = new LinkedHashMap<>(inside.environment());
        outside.putAll(landlock.helper().environment());
        return new FencedStart(landlock.before(inside.argv()), Collections.unmodifiableMap(outside));
    }

    private static FencedStart startVariablesInside(List<String> command, Map<String, String> environment,
                                                    Map<String, String> jclawEnvironment,
                                                    Predicate<String> onlyInside) {
        var outside = new LinkedHashMap<String, String>();
        var set = new TreeMap<String, String>();
        environment.forEach((name, value) -> {
            if (setInside(name) || onlyInside.test(name)) set.put(name, value);
            else outside.put(name, value);
        });
        var unset = new TreeSet<String>();
        jclawEnvironment.forEach((name, value) -> {
            if (!setInside(name)) return;
            outside.put(name, value);
            if (!set.containsKey(name)) unset.add(name);
        });
        if (set.isEmpty() && unset.isEmpty()) return new FencedStart(List.copyOf(command), Collections.unmodifiableMap(outside));
        var argv = new ArrayList<String>(List.of(INSIDE_ENV));
        argv.addAll(unset.stream().flatMap(name -> Stream.of("-u", name)).toList());
        argv.add("--");
        set.forEach((name, value) -> argv.add(name + "=" + value));
        argv.addAll(command);
        return new FencedStart(List.copyOf(argv), Collections.unmodifiableMap(outside));
    }

    private static boolean setInside(String name) {
        return SubprocessEnv.isLoaderVariable(name) || SHELL_START_VARIABLES.contains(name)
                || name.startsWith(BASH_FUNCTION_PREFIX);
    }

    /** {@link MainFenceSignalFilter#current()} for the fence, which fails closed without it. */
    private static Path mainFenceSignalFilter() {
        try {
            return MainFenceSignalFilter.current();
        } catch (IOException | IllegalArgumentException e) {
            throw new SandboxUnavailableException("the fence cannot load its signal filter: " + e.getMessage());
        }
    }

    /**
     * Where {@code binary} is on {@code path}, JClaw's own {@code PATH}, the one a {@link ProcessBuilder} searches;
     * public so a test can pin it on any host.
     *
     * @throws SandboxUnavailableException when no folder on it holds an executable file of that name
     */
    public static Path onJclawPath(String binary, @Nullable String path) {
        for (var dir : Objects.requireNonNullElse(path, "").split(File.pathSeparator)) {
            if (dir.isEmpty()) continue;
            var candidate = Path.of(dir, binary);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate.toAbsolutePath();
        }
        throw new SandboxUnavailableException("'%s' is not on JClaw's PATH".formatted(binary));
    }

    /**
     * The mounts that keep the Main Agent's fenced commands from the services running as JClaw's own user (JF-684),
     * public so a test can pin them on any host. Such a service starts what a client asks for outside the fence,
     * where none of its limits hold: {@code systemd-run --user}, or a tmux or screen server the operator started.
     * Each folder they listen in becomes an empty one of the command's own, with the mode its owner needs, so the
     * command's own tmux, screen or runtime folder still works within it. The tmpfs goes over {@code /run/user}, not
     * the user's folder in it: a login while a command runs mounts the user's new folder in the command's namespace
     * too, beneath that tmpfs, where the command does not see it (measured with shared mount propagation). As root,
     * every service under {@code /run} runs as JClaw's user, the system's systemd included, so {@code rootRuntime}
     * replaces the user's folders. tmux listens in {@code /tmp}, which the fence keeps, and so does an X server, whose
     * folder stays writable by all as on the host, so the command's own Xvfb still listens there. The X server's
     * abstract socket is no mount's to hide while the fence shares the network namespace: {@link MainFenceLandlock}
     * closes it where the kernel can, and elsewhere {@link #displayCookies} does where the server checks the cookie,
     * for the cookie files that method names.
     *
     * @param existing    which of {@link #LINUX_SAME_USER_SERVICE_DIRS}, {@link #tmuxFolder} and {@code /tmp/.X11-unix}
     *                    are directories here: a tmpfs needs its mount point, and bwrap would make a missing one,
     *                    readable to all
     * @param rootRuntime {@link #linuxOwnRuntime} when JClaw runs as root, else null
     * @param perms       whether this bwrap takes {@code --perms} ({@link #mainFenceTakesPerms}); without it each folder
     *                    is still emptied, at bwrap's 0755, where the command's own tmux and screen refuse it
     */
    public static List<String> mainFenceServiceMounts(long uid, Set<String> existing, @Nullable List<String> rootRuntime,
                                                      boolean perms) {
        var out = new ArrayList<String>();
        if (rootRuntime != null) {
            out.addAll(rootRuntime);
        } else {
            if (existing.contains(LINUX_USER_RUNTIME)) {
                out.addAll(List.of("--tmpfs", LINUX_USER_RUNTIME));
                out.addAll(withMode(perms, "0700", "--dir", LINUX_USER_RUNTIME + "/" + uid));
            }
            if (existing.contains(LINUX_SCREEN_SOCKETS)) out.addAll(withMode(perms, "1777", "--tmpfs", LINUX_SCREEN_SOCKETS));
        }
        var tmux = tmuxFolder(uid);
        if (existing.contains(tmux)) out.addAll(withMode(perms, "0700", "--tmpfs", tmux));
        var x11 = LINUX_TMP + "/" + X11_SOCKETS;
        if (existing.contains(x11)) out.addAll(withMode(perms, "1777", "--tmpfs", x11));
        return List.copyOf(out);
    }

    private static List<String> withMode(boolean perms, String mode, String mount, String path) {
        return perms ? List.of("--perms", mode, mount, path) : List.of(mount, path);
    }

    /** Where tmux keeps its servers' sockets when {@code TMUX_TMPDIR} is unset; it refuses the folder unless private. */
    private static String tmuxFolder(long uid) {
        return LINUX_TMP + "/tmux-" + uid;
    }

    /**
     * Which service folders {@link #mainFenceServiceMounts} covers here, public so a test can aim it at a {@code tmp}
     * of its own in place of {@code /tmp}. tmux's folder is made first when missing, private as tmux makes it: bwrap
     * would make it readable to all in the host's {@code /tmp}, where tmux then refuses it, and a server the operator
     * started while a command ran would listen where the fence's mount is not. One already there is left as it is.
     * The X server's folder is never made: an X server wants it root's.
     *
     * @throws SandboxUnavailableException when {@code uid} is unknown (negative): the folders are found by it, and
     *         under a wrong one the operator's would stay in reach
     */
    public static Set<String> existingServiceFolders(long uid, Path tmp) {
        if (uid < 0) throw new SandboxUnavailableException(UID_UNKNOWN);
        var tmux = tmp.resolve("tmux-" + uid);
        try {
            Files.createDirectory(tmux, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (IOException _) {
            // Already there, or /tmp refuses it, in which case no tmux server can listen there either.
        }
        var fixed = LINUX_SAME_USER_SERVICE_DIRS.stream().filter(dir ->
                Files.isDirectory(Objects.requireNonNull(SandboxHiddenRoots.lexical(dir)), LinkOption.NOFOLLOW_LINKS));
        var inTmp = Stream.of(tmux, tmp.resolve(X11_SOCKETS))
                .filter(dir -> Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)).map(Path::toString);
        return Stream.concat(fixed, inTmp).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * The cookie files the Main Agent's fence puts {@code /dev/null} over (JF-701, JF-782), the X display's and its
     * session manager's, public so a test can aim it at files of its own: the ones {@code XAUTHORITY} and
     * {@code ICEAUTHORITY} name in {@code jclawEnvironment}, JClaw's own, then {@code .Xauthority} and
     * {@code .ICEauthority} in that environment's {@code HOME}, which JClaw's commands inherit, and in
     * {@code userHome}, the user's home from the password database, then {@code sessionNamed}
     * ({@link #sessionCookieNames}), each at its real path and once. Without the cookie an X server that checks it
     * refuses a fenced client on its abstract socket too, which only {@link MainFenceLandlock} closes otherwise, and
     * xsm, a session manager, refuses one on its socket in {@code /tmp/.ICE-unix}, which stays in reach (both
     * measured). Only a regular file named by an absolute path is covered: over a missing one bwrap would leave an
     * empty file in its folder, over a folder it would start nothing. One beneath a folder {@code serviceMounts}
     * empties is out of reach already.
     */
    public static List<Path> displayCookies(Map<String, String> jclawEnvironment, String userHome,
                                            List<String> sessionNamed, List<String> serviceMounts) {
        var emptied = emptiedBy(serviceMounts);
        var named = new ArrayList<@Nullable Path>();
        for (var variable : COOKIE_VARIABLES) {
            var value = jclawEnvironment.get(variable);
            if (value != null) named.add(SandboxHiddenRoots.lexical(value));
        }
        for (var home : List.of(jclawEnvironment.getOrDefault("HOME", ""), userHome)) {
            named.add(cookieIn(home, XAUTHORITY_FILE));
            named.add(cookieIn(home, ICEAUTHORITY_FILE));
        }
        named.addAll(sessionNamed.stream().<@Nullable Path>map(SandboxHiddenRoots::lexical).toList());
        var out = new LinkedHashSet<Path>();
        for (var path : named) {
            if (path == null || !path.isAbsolute()) continue;
            var real = realPath(path.toString());
            if (real == null || !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) continue;
            if (emptied.stream().noneMatch(real::startsWith)) out.add(real);
        }
        return List.copyOf(out);
    }

    private static @Nullable Path cookieIn(String home, String file) {
        var path = SandboxHiddenRoots.lexical(home);
        return path == null ? null : path.resolve(file);
    }

    /**
     * The cookie files the X sessions running here name beyond JClaw's own environment (JF-782), public so a test can
     * aim it at a {@code proc} of its own: each X server's {@code -auth} file, which one run as the user keeps in
     * {@code /tmp} under {@code xvfb-run} or {@code startx}, whatever the server's name ({@link #cookieNamesOf}), and
     * the {@code XAUTHORITY} and {@code ICEAUTHORITY} a process was started with, where a display manager hands the
     * session a file of its own: SDDM's {@code /tmp/xauth_*}, LightDM's {@code /run/lightdm/<user>/xauthority}. JClaw
     * started as a service shares none of these names, and a fenced command read each such file and reached the
     * display or the session manager with it (measured). In pid order, each once, and only an absolute path to a file
     * {@code uid} owns, so that no process has the fence cover another user's file or a system one.
     *
     * <p>Whatever a process names, every fenced start covers, so only a process {@code uid} runs outside every sandbox,
     * and none that starts one, may name one:
     * <ul>
     * <li>in JClaw's user namespace, which a fenced command never is ({@link #inOwnUserNamespace}). A JClaw not run as
     * root reads no other uid's namespace there (measured);</li>
     * <li>whose real, effective, saved and filesystem uid are all {@code uid}, started with no privileges its starter
     * lacked (AT_SECURE): a setuid program keeps its starter's argv and environment, and su, sudo-rs and sudo.ws at
     * their password prompts kept the starter's real uid (measured);</li>
     * <li>not one of the two JClaw starts outside each Linux sandbox ({@link #startsASandbox}), which carry the
     * command's own environment, the model's {@code env} included, and a stdio MCP server's arguments (measured).</li>
     * </ul>
     * Any other such process, one JClaw started included, can change the files it names itself, so naming one gains it
     * nothing. And the Xvfb that a stdio MCP server run without the fence starts through {@code xvfb-run}, for a
     * browser that shows its window, must name its cookie: skipped as JClaw's, it left a fenced command typing into
     * that display (measured with an xterm). A process that ends while it is read, or whose files JClaw may not read,
     * names nothing.
     *
     * <p>A read here waits as long as the process it reads is stuck: the fence takes this through
     * {@link SessionCookieScan}, which bounds each step of it.
     */
    public static List<String> sessionCookieNames(Path proc, long uid) {
        return sessionCookieNames(proc, uid, _ -> {});
    }

    /**
     * As {@link #sessionCookieNames(Path, long)}, telling {@code reading} what it reads before each step that can wait:
     * the list of processes, each process by its pid and, once its {@code cmdline} is read, its program, then each file
     * named, so {@link SessionCookieScan} can name what a stuck read waits on.
     */
    static List<String> sessionCookieNames(Path proc, long uid, Consumer<String> reading) {
        reading.accept("the processes in " + proc);
        var own = userNamespace(proc.resolve("self"));
        if (own == null) return List.of();
        var pids = new TreeMap<Long, Path>();
        try (var entries = Files.newDirectoryStream(proc)) {
            for (var entry : entries) {
                var name = entry.getFileName().toString();
                if (PID.matcher(name).matches()) pids.put(Long.parseLong(name), entry);
            }
        } catch (IOException | DirectoryIteratorException _) {
            return List.of();
        }
        var out = new LinkedHashSet<String>();
        for (var process : pids.entrySet()) {
            var dir = process.getValue();
            reading.accept("process " + process.getKey());
            if (!own.equals(userNamespace(dir))) continue;
            var argv = nulSeparated(dir.resolve("cmdline"));
            if (argv.isEmpty() || startsASandbox(argv)) continue;
            reading.accept(processNamed(process.getKey(), argv.getFirst()));
            // Most of a desktop session's processes inherit one XAUTHORITY: checking each again would double the scan.
            if (out.containsAll(cookieNamesOf(argv, dir))) continue;
            out.addAll(namedByOneProcess(dir, own, uid));
        }
        var owned = new ArrayList<String>();
        for (var name : out) {
            reading.accept("the file " + name);
            if (ownedBy(name, uid)) owned.add(name);
        }
        return List.copyOf(owned);
    }

    private static String processNamed(long pid, String argv0) {
        var program = argv0.substring(argv0.lastIndexOf('/') + 1);
        return program.isEmpty() ? "process " + pid : "process " + pid + " (" + program + ")";
    }

    /**
     * What the process at {@code dir} names where it may choose ({@link #sessionCookieNames}), every file read between
     * two reads of its start time, or nothing. A pid freed while the scan reads it can pass to a fenced command's
     * process, whose names would then pass the uid and AT_SECURE checks; the same start time before and after shows
     * that one process gave them all.
     */
    private static List<String> namedByOneProcess(Path dir, String own, long uid) {
        var started = startTime(dir);
        if (started == null || !own.equals(userNamespace(dir))) return List.of();
        var argv = nulSeparated(dir.resolve("cmdline"));
        if (argv.isEmpty() || startsASandbox(argv)) return List.of();
        var named = cookieNamesOf(argv, dir);
        if (!runsAsOnly(dir, uid) || startedPrivileged(dir) || !started.equals(startTime(dir))) return List.of();
        return named;
    }

    /** The start time in the process's {@code stat}, its 22nd field, counted after its name, which may hold ')'. */
    private static @Nullable String startTime(Path processDir) {
        try {
            var stat = new String(Files.readAllBytes(processDir.resolve("stat")), StandardCharsets.ISO_8859_1);
            var fields = stat.substring(stat.lastIndexOf(')') + 1).strip().split(" ");
            return stat.contains(")") && fields.length > STAT_START_TIME ? fields[STAT_START_TIME] : null;
        } catch (IOException _) {
            return null;
        }
    }

    /**
     * Whether {@code argv} is a bwrap's, wherever its parent is, since one outlives a JClaw that stops without killing
     * it, or the shell {@link #withSignalFilter} starts bwrap through, until it becomes bwrap, by its exact script.
     */
    private static boolean startsASandbox(List<String> argv) {
        var program = argv.getFirst();
        return program.equals(BWRAP) || program.endsWith("/" + BWRAP)
                || argv.size() >= SIGNAL_FILTER_SHELL.size()
                        && argv.subList(0, SIGNAL_FILTER_SHELL.size()).equals(SIGNAL_FILTER_SHELL);
    }

    /**
     * The {@code -auth} files on {@code argv}, then the cookie variables. Any program's {@code -auth} counts, not only
     * an X server's by name: a list of names misses a server it does not list, which leaves that display's cookie
     * readable, while a tool's own {@code -auth} file that fenced commands then see empty is a visible fault that
     * keeps no secret from anyone (JF-782 comment 18308).
     */
    private static List<String> cookieNamesOf(List<String> argv, Path processDir) {
        var out = new ArrayList<String>();
        for (int i = 1; i + 1 < argv.size(); i++) {
            if (argv.get(i).equals(X_SERVER_AUTH)) out.add(argv.get(i + 1));
        }
        out.addAll(nulSeparated(processDir.resolve("environ")).stream()
                .flatMap(entry -> COOKIE_VARIABLES.stream().filter(variable -> entry.startsWith(variable + "="))
                        .map(variable -> entry.substring(variable.length() + 1)))
                .toList());
        return out;
    }

    private static @Nullable String userNamespace(Path processDir) {
        try {
            return Files.readSymbolicLink(processDir.resolve("ns").resolve("user")).toString();
        } catch (IOException | UnsupportedOperationException _) {
            return null;
        }
    }

    private static boolean runsAsOnly(Path processDir, long uid) {
        try {
            var status = new String(Files.readAllBytes(processDir.resolve("status")), StandardCharsets.ISO_8859_1);
            var uids = STATUS_UIDS.matcher(status);
            if (!uids.find()) return false;
            for (int i = 1; i <= uids.groupCount(); i++) {
                if (Long.parseLong(uids.group(i)) != uid) return false;
            }
            return true;
        } catch (IOException | NumberFormatException _) {
            return false;
        }
    }

    /**
     * AT_SECURE in the process's auxv, native-endian pairs as wide as its program's words: a 32-bit program on a 64-bit
     * kernel has 32-bit pairs, which read as 64-bit ones never show AT_SECURE. True where either cannot be read.
     */
    private static boolean startedPrivileged(Path processDir) {
        int width;
        ByteBuffer auxv;
        try {
            width = wordBytes(processDir.resolve("exe"));
            auxv = ByteBuffer.wrap(Files.readAllBytes(processDir.resolve("auxv"))).order(ByteOrder.nativeOrder());
        } catch (IOException _) {
            return true;
        }
        while (auxv.remaining() >= 2 * width) {
            var type = width == Long.BYTES ? auxv.getLong() : Integer.toUnsignedLong(auxv.getInt());
            var value = width == Long.BYTES ? auxv.getLong() : Integer.toUnsignedLong(auxv.getInt());
            if (type == AT_SECURE) return value != 0;
            if (type == AT_NULL) break;
        }
        return true;
    }

    private static int wordBytes(Path exe) throws IOException {
        byte[] header;
        try (var in = Files.newInputStream(exe)) {
            header = in.readNBytes(ELF_CLASS + 1);
        }
        if (header.length > ELF_CLASS && Arrays.equals(header, 0, ELF_MAGIC.length, ELF_MAGIC, 0, ELF_MAGIC.length)) {
            if (header[ELF_CLASS] == 1) return Integer.BYTES;
            if (header[ELF_CLASS] == 2) return Long.BYTES;
        }
        throw new IOException("not an ELF program: " + exe);
    }

    private static boolean ownedBy(String name, long uid) {
        var path = SandboxHiddenRoots.lexical(name);
        if (path == null || !path.isAbsolute()) return false;
        try {
            return ((Number) Files.getAttribute(path, "unix:uid")).longValue() == uid;
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException _) {
            return false;
        }
    }

    /** A procfs {@code cmdline} or {@code environ} as its entries, or none where it cannot be read. */
    private static List<String> nulSeparated(Path file) {
        try {
            var text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            return text.isEmpty() ? List.of() : List.of(text.split(String.valueOf((char) 0)));
        } catch (IOException _) {
            return List.of();
        }
    }

    /**
     * {@link OwnAttachListener#own()} for the fence, which fails closed: a command started with JClaw's
     * socket in reach could read from its memory what the fence hides on disk.
     */
    private static @Nullable Path ownAttachSocket() {
        try {
            return OwnAttachListener.own();
        } catch (IOException e) {
            throw new SandboxUnavailableException("the fence cannot cover JClaw's own attach socket: " + e.getMessage());
        }
    }

    /**
     * The temp folder of a custom agent's run on macOS, one per write root, inside this user's temp folder.
     * macOS shares that folder between every program the user runs, their control sockets included, so the
     * run's {@code TMPDIR} is this one and a socket in it is the only one in a temp folder the run reaches.
     * The name is short because a socket's path holds 103 bytes.
     */
    public static Path customAgentTempDir(File writeRoot) {
        var temp = SandboxHiddenRoots.lexical(System.getProperty("java.io.tmpdir", ""));
        if (temp == null || !temp.isAbsolute()) {
            throw new SandboxUnavailableException("the temp folder (java.io.tmpdir) is not an absolute path");
        }
        return temp.resolve("jclaw-%08x".formatted(writeRoot.getAbsolutePath().hashCode()));
    }

    /**
     * {@code temp} as a plain folder, at its path with the symlinks above it resolved: Seatbelt matches
     * {@code /private/var}, never {@code /var}. Its own name is never resolved. The folder that holds it is
     * writable to every run, so a link can stand at that name, and the profile would open the sockets of
     * whatever folder a followed link led to. Anything there that is not a folder is replaced by one.
     */
    private static String plainFolderRealPath(Path temp) {
        var shared = temp.getParent();
        var name = temp.getFileName();
        try {
            if (shared == null || name == null) throw new IOException("it has no folder above it");
            if (!Files.isDirectory(temp, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(temp);
                Files.createDirectory(temp);
            }
            return shared.toRealPath().resolve(name).toString();
        } catch (IOException e) {
            throw new SandboxUnavailableException("the run's temp folder %s could not be made: %s".formatted(temp, e));
        }
    }

    /** {@code path} with its symlinks resolved, or null when nothing is there. */
    private static @Nullable Path realPath(String path) {
        var lexical = SandboxHiddenRoots.lexical(path);
        try {
            return lexical == null ? null : lexical.toRealPath();
        } catch (IOException _) {
            return null;
        }
    }

    /**
     * What a test puts in place of the sandbox for {@link #wrapCustomAgentShell}, {@link #wrapMainFence},
     * {@link #wrapMcpServer}, {@link #wrapScript} and {@link #wrapJclawEdit}, and for the {@link #jclawEditOnLinux} and
     * {@link #jclawEditUnavailable} checks, alone: the binary ({@link #PASSTHROUGH}, the argv unwrapped) or the
     * readiness probe ({@link #unavailable}).
     */
    public record CustomAgentOverride(boolean passthrough, @Nullable String unavailableReason) {
        public static final CustomAgentOverride NONE = new CustomAgentOverride(false, null);
        public static final CustomAgentOverride PASSTHROUGH = new CustomAgentOverride(true, null);

        public static CustomAgentOverride unavailable(String reason) {
            return new CustomAgentOverride(false, reason);
        }
    }

    /** Test seam: ShellSandboxDefaults sets it and resets it to {@link CustomAgentOverride#NONE}. */
    public static void setCustomAgentOverrideForTest(CustomAgentOverride override) {
        CUSTOM_AGENT_OVERRIDE.set(override);
    }

    /**
     * The directories of {@code pathEnv} a hidden-home profile reopens for reading: each absolute entry
     * strictly below {@code home} on a path-segment boundary, then its canonical path when that differs
     * and is also below {@code home}, once each in PATH order.
     */
    public static List<String> homeReadReopens(@Nullable String pathEnv, String home) {
        return homeReadReopens(pathEnv, home, List.of());
    }

    /**
     * {@link #homeReadReopens(String, String)} with the operator's {@link #HOME_READS_KEY} folders after the
     * {@code PATH} ones, each held to the same rule: strictly below {@code home}, plus its canonical path when
     * that is also below it.
     */
    public static List<String> homeReadReopens(@Nullable String pathEnv, String home, List<String> extra) {
        if (home.isBlank()) return List.of();
        var homePath = SandboxHiddenRoots.lexical(home);
        if (homePath == null) return List.of();
        var entries = new ArrayList<String>();
        if (pathEnv != null) entries.addAll(List.of(pathEnv.split(File.pathSeparator)));
        entries.addAll(extra);
        var out = new LinkedHashSet<String>();
        for (var entry : entries) {
            var p = SandboxHiddenRoots.lexical(entry);
            if (entry.isEmpty() || p == null || !p.isAbsolute() || !strictlyBelow(p, homePath)) continue;
            out.add(p.toString());
            var canonical = SandboxHiddenRoots.canonical(p);
            if (strictlyBelow(canonical, homePath)) out.add(canonical.toString());
        }
        return List.copyOf(out);
    }

    private static boolean strictlyBelow(Path p, Path home) {
        return p.startsWith(home) && !p.equals(home);
    }

    /** Whether this host has the OS sandbox mechanism {@link #wrap} would use, and why not when it lacks one. */
    public record Availability(boolean available, String mechanism, String reason) {}

    /**
     * Whether the sandbox can start on this host: on Linux a real {@code bwrap} launch, on macOS the
     * {@code sandbox-exec} lookup. The one readiness check behind {@code GET /api/sandbox} and every
     * {@link #wrap} that confines.
     */
    public static Availability availability() {
        var os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String binary;
        if (os.contains("mac") || os.contains("darwin")) {
            binary = SANDBOX_EXEC;
        } else if (os.contains("linux")) {
            binary = BWRAP;
        } else {
            return new Availability(false, "",
                    "this platform (%s) has no supported sandbox".formatted(System.getProperty("os.name")));
        }
        var failure = binary.equals(BWRAP) ? bwrapLaunchFailure() : missingSandboxExec();
        return failure == null
                ? new Availability(true, binary, "")
                : new Availability(false, binary, "'%s' is not available: %s".formatted(binary, failure));
    }

    /**
     * {@link #availability()} with bwrap launched again even where it launched before, so a sandbox that stopped
     * starting while JClaw ran is seen (JF-1053). Its success is kept for the wraps, as any other launch's is.
     */
    public static Availability availabilityNow() {
        bwrapLaunched = false;
        return availability();
    }

    /**
     * Why {@code bwrap} cannot start a sandbox here, or null when it can. {@code bwrap} on PATH is not
     * enough: a kernel without unprivileged user namespaces, or Docker's default seccomp profile, lets
     * it start and then refuses its namespaces.
     */
    private static @Nullable String bwrapLaunchFailure() {
        if (bwrapLaunched) return null;
        var argv = new ArrayList<>(RUNS_AS_ROOT ? BWRAP_PROBE_AS_ROOT : BWRAP_PROBE);
        if (SANDBOX_PROGRAM_FOR_TEST.isBound()) argv.set(0, SANDBOX_PROGRAM_FOR_TEST.get().toString());
        var probe = ExecutableProbeSupport.probeCapturing(argv, "");
        if (probe.available()) {
            bwrapLaunched = true;
            return null;
        }
        var reason = failureLine(probe);
        if ("1".equals(System.getenv("JCLAW_CONTAINER"))) {
            reason += "; in Docker, start the container with the seccomp profile and apparmor=unconfined that docker-compose.yml names,"
                    + " and on an Ubuntu 23.10+ host add the bwrap AppArmor profile, as INSTALL.md describes";
        } else if (reason.contains("setting up uid map")) {
            // Ubuntu 23.10+ refuses a user namespace to a program no AppArmor profile grants one (JF-413).
            reason += "; on Ubuntu 23.10 or later, add the bwrap AppArmor profile INSTALL.md describes";
        }
        return reason;
    }

    /** What a failed probe printed first, cut to {@link #PROBE_LINE_LIMIT}, or the probe's own reason when it printed nothing. */
    static String failureLine(ExecutableProbeSupport.CapturedResult probe) {
        var raw = probe.output();
        var firstLine = (raw == null ? "" : raw.strip()).lines().findFirst().orElse("").strip();
        return firstLine.isEmpty() ? probe.reason()
                : firstLine.substring(0, Math.min(firstLine.length(), PROBE_LINE_LIMIT));
    }

    /**
     * The PID namespace a confined run gets on this host, every run but the Main Agent's fence: {@link LinuxPids#OWN}
     * where a launch shows the kernel mounts its procfs, else {@link LinuxPids#OWN_UNDER_OUTER_PROC}. Never
     * {@link LinuxPids#SHARED}: where neither starts, the run is refused.
     */
    private static LinuxPids confinedRunPids() {
        var known = confinedRunPids;
        if (known != null) return known;
        var failure = "";
        for (var pids : List.of(LinuxPids.OWN, LinuxPids.OWN_UNDER_OUTER_PROC)) {
            var probe = ExecutableProbeSupport.probeCapturing(pidNamespaceProbe(pids, RUNS_AS_ROOT), "");
            if (probe.available()) {
                if (pids == LinuxPids.OWN_UNDER_OUTER_PROC) {
                    EventLogger.info("tool", "Sandbox: no new /proc can be mounted here (" + failure + "), so confined"
                            + " commands and coding runs run in their own PID namespace under this host's /proc: ps fails in them");
                }
                confinedRunPids = pids;
                return pids;
            }
            failure = failureLine(probe);
        }
        throw new SandboxUnavailableException(
                "'%s' cannot start a confined run's namespaces: %s".formatted(BWRAP, failure));
    }

    /**
     * Whether this bwrap takes {@code --perms} for {@link #mainFenceServiceMounts}, once it has started the Main
     * Agent's fence here although {@link #availability} passed. A setuid bwrap needs no user namespace for
     * {@link #BWRAP_PROBE}, and a host with them turned off, the usual reason to make bwrap setuid, passes it; the fence
     * always asks for one ({@link #mainFenceLinuxArgv}). bubblewrap 0.5.0 added {@code --perms}, and Rocky Linux, RHEL
     * and AlmaLinux 8 ship 0.4.0, which refuses it ("Unknown option --perms", measured on Rocky 8): there
     * {@link #mainFenceProbe} decides, and the fence runs without the modes.
     *
     * @throws SandboxUnavailableException when bwrap cannot start the fence's user namespace
     */
    private static boolean mainFenceTakesPerms() {
        var forTest = MAIN_FENCE_PROBES_FOR_TEST.isBound() ? MAIN_FENCE_PROBES_FOR_TEST.get() : null;
        var known = mainFencePerms;
        if (forTest == null && known != null) return known;
        var withPerms = ExecutableProbeSupport.probeCapturing(
                forTest == null ? mainFencePermsProbe(RUNS_AS_ROOT) : forTest.withPerms(), "");
        var perms = withPerms.available();
        if (!perms) {
            var plain = ExecutableProbeSupport.probeCapturing(forTest == null ? mainFenceProbe(RUNS_AS_ROOT) : forTest.plain(), "");
            if (!plain.available()) {
                throw new SandboxUnavailableException(
                        "'%s' cannot start the Main Agent's user namespace: %s".formatted(BWRAP, failureLine(plain)));
            }
            EventLogger.info("tool", "Sandbox: this bwrap refuses --perms, which bubblewrap 0.5.0 added ("
                    + failureLine(withPerms) + "), so the Main Agent's commands get the folders of the services running"
                    + " as JClaw's user empty at mode 755, where a tmux or screen of their own refuses them");
        }
        if (forTest == null) mainFencePerms = perms;
        return perms;
    }

    /**
     * Test seam (JF-345): run {@code body} with {@code probe} launched in place of {@link #mainFencePermsProbe},
     * {@link #mainFenceProbe} and {@link #mainFenceFilterProbe}, every time and with nothing kept, so the refusal a
     * host with user namespaces turned off gets can be taken on demand. Bound on this thread only, which is the
     * thread {@code ShellExecTool.execute} and an MCP server's start wrap on. {@code CapabilityRulesTest} fails the
     * build if anything in {@code app/} calls it.
     */
    public static <T> T callWithMainFenceProbeForTest(List<String> probe, Supplier<T> body) {
        return ScopedValue.where(MAIN_FENCE_PROBES_FOR_TEST,
                new MainFenceProbes(List.copyOf(probe), List.copyOf(probe), List.copyOf(probe))).call(body::get);
    }

    /**
     * Test seam (JF-684): as {@link #callWithMainFenceProbeForTest(List, Supplier)}, with {@code withPerms} launched in
     * place of {@link #mainFencePermsProbe} and {@code plain} in place of {@link #mainFenceProbe}, so the fence a
     * bwrap older than {@code --perms} gets can be taken on any bwrap. The filter's probe runs for real.
     */
    public static <T> T callWithMainFenceProbeForTest(List<String> withPerms, List<String> plain, Supplier<T> body) {
        return ScopedValue.where(MAIN_FENCE_PROBES_FOR_TEST,
                new MainFenceProbes(List.copyOf(withPerms), List.copyOf(plain), null)).call(body::get);
    }

    /**
     * Test seam (JF-686): as {@link #callWithMainFenceProbeForTest(List, List, Supplier)}, with {@code filtered}
     * launched in place of {@link #mainFenceFilterProbe}, so the refusal a host whose bwrap cannot load a seccomp
     * program gets can be taken on any bwrap.
     */
    public static <T> T callWithMainFenceProbeForTest(List<String> withPerms, List<String> plain, List<String> filtered,
                                                      Supplier<T> body) {
        return ScopedValue.where(MAIN_FENCE_PROBES_FOR_TEST,
                new MainFenceProbes(List.copyOf(withPerms), List.copyOf(plain), List.copyOf(filtered))).call(body::get);
    }

    /**
     * Test seam (JF-1053): run {@code body} with {@code program} launched in place of {@code sandbox-exec} or
     * {@code bwrap} by the readiness probes behind {@link #availability}, so a test has the sandbox stop starting and
     * start again. A bwrap success it launches is kept as any launch's is, so a test that bound it ends with
     * {@link #availabilityNow} outside it, which puts back this host's own answer. Bound on this thread only.
     * {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T> T callWithSandboxProgramForTest(Path program, Supplier<T> body) {
        return ScopedValue.where(SANDBOX_PROGRAM_FOR_TEST, program).call(body::get);
    }

    /**
     * Test seam (JF-701): run {@code body} with {@code environment} taken as JClaw's own and {@code userHome} as the
     * user's home where the fence looks for the cookies ({@link #displayCookies}), so a test has the fence hide cookie
     * files of its own: it cannot change JClaw's environment or the password database, and the home folder's
     * {@code .Xauthority} is the operator's display's. The files the running session names
     * ({@link #sessionCookieNames}) still come from the processes running. Bound on this thread only, which the fence
     * wraps on.
     * {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T> T callWithDisplayEnvironmentForTest(Map<String, String> environment, String userHome,
                                                          Supplier<T> body) {
        return ScopedValue.where(DISPLAY_ENVIRONMENT_FOR_TEST,
                new DisplayEnvironment(Map.copyOf(environment), userHome, null)).call(body::get);
    }

    /**
     * Test seam (JF-826): as {@link #callWithDisplayEnvironmentForTest(Map, String, Supplier)}, with the files the
     * running session names taken from {@code scan}, so a test has a {@code proc} of its own, with a read in it that
     * does not answer, hold up the fence's start.
     */
    public static <T> T callWithDisplayEnvironmentForTest(Map<String, String> environment, String userHome,
                                                          SessionCookieScan scan, Supplier<T> body) {
        return ScopedValue.where(DISPLAY_ENVIRONMENT_FOR_TEST,
                new DisplayEnvironment(Map.copyOf(environment), userHome, scan)).call(body::get);
    }

    /**
     * Refuses a start where bwrap cannot load the seccomp program in {@code filter}, as a kernel without seccomp filters or a
     * container runtime that refuses a nested one does: the other probes load none, and every command would fail on bwrap's
     * own error instead.
     *
     * @throws SandboxUnavailableException {@code refusal} with bwrap's first line in it
     */
    private static void requireFilterLoads(Path bwrap, Path filter, String refusal) {
        var forTest = MAIN_FENCE_PROBES_FOR_TEST.isBound() ? MAIN_FENCE_PROBES_FOR_TEST.get().filtered() : null;
        if (forTest == null && filterLoaded) return;
        var probe = ExecutableProbeSupport.probeCapturing(
                forTest == null ? mainFenceFilterProbe(RUNS_AS_ROOT, bwrap, filter) : forTest, "");
        if (!probe.available()) {
            throw new SandboxUnavailableException(refusal.formatted(failureLine(probe)));
        }
        if (forTest == null) filterLoaded = true;
    }

    /** {@link #mainFenceProbe} loading the signal filter as the fence does. Public so a test can pin it. */
    public static List<String> mainFenceFilterProbe(boolean asRoot, Path bwrap, Path filter) {
        return withSignalFilter(mainFenceProbe(asRoot), bwrap, filter);
    }

    /**
     * bwrap as the Main Agent's fence starts it, for {@link MainFenceLandlock} to probe its step in: the whole
     * filesystem as it is, since the step may be a file under {@code data/}. Public so a test can pin it.
     */
    public static List<String> mainFenceLandlockProbe(boolean asRoot) {
        var out = new ArrayList<String>(List.of(BWRAP));
        if (asRoot) out.addAll(ROOT_FLAGS);
        out.addAll(List.of("--dev-bind", "/", "/"));
        return inOwnUserNamespace(out);
    }

    /** {@link #BWRAP_PROBE} as the Main Agent's fence starts it, in a user namespace of its own. Public so a test can pin it. */
    public static List<String> mainFenceProbe(boolean asRoot) {
        return inOwnUserNamespace(asRoot ? BWRAP_PROBE_AS_ROOT : BWRAP_PROBE);
    }

    /** {@link #mainFenceProbe} with the {@code --perms} {@link #mainFenceServiceMounts} gives a tmpfs. Public so a test can pin it. */
    public static List<String> mainFencePermsProbe(boolean asRoot) {
        var out = new ArrayList<String>(mainFenceProbe(asRoot));
        out.addAll(out.lastIndexOf("--tmpfs"), List.of("--perms", "0700"));
        return List.copyOf(out);
    }

    /**
     * {@link #BWRAP_PROBE} as a confined run starts it: in a user namespace, the PID namespace
     * {@code pids} names and a session of its own. Public so a test can pin it on any host.
     */
    public static List<String> pidNamespaceProbe(LinuxPids pids, boolean asRoot) {
        var out = new ArrayList<String>(inOwnUserNamespace(asRoot ? BWRAP_PROBE_AS_ROOT : BWRAP_PROBE));
        out.addAll(out.indexOf("--ro-bind"), OWN_PIDS_AND_SESSION);
        if (pids == LinuxPids.OWN_UNDER_OUTER_PROC) {
            int proc = out.indexOf("--proc");
            out.subList(proc, proc + 2).clear();
        }
        return List.copyOf(out);
    }

    /** Whether a run confined under {@code configKey} loses the network: only a native tool's, and only on {@code deny}. */
    private static boolean deniesNetwork(String configKey) {
        return configKey.equals(SHELL_SANDBOX_KEY)
                && "deny".equalsIgnoreCase(ConfigService.get(SHELL_NETWORK_KEY, "").strip());
    }

    /**
     * The folders {@link #HOME_READS_KEY} lists, absolute and valid: an entry {@link #homeReadsRejection} would
     * refuse is skipped, so a value stored before a rule tightened opens nothing it should not.
     */
    public static List<String> extraHomeReads(String home) {
        var value = ConfigService.get(HOME_READS_KEY, "");
        var out = new ArrayList<String>();
        for (var entry : value.split(",")) {
            var path = entry.strip();
            if (path.isEmpty() || homeReadsRejection(path, home) != null) continue;
            var absolute = expandHome(path, home);
            if (absolute != null) out.add(absolute);
        }
        return List.copyOf(out);
    }

    /** {@code path} made absolute (a leading {@code ~/} is {@code home}) and normalized, or null when it is no valid path. */
    private static @Nullable String expandHome(String path, String home) {
        if (!path.startsWith("~/")) {
            var lexical = SandboxHiddenRoots.lexical(path);
            return lexical == null ? null : lexical.toString();
        }
        var homePath = SandboxHiddenRoots.lexical(home);
        return homePath == null ? null : homePath.resolve(path.substring(2)).normalize().toString();
    }

    /** Why {@code entry} cannot name a folder in a setting, or null. */
    private static @Nullable String folderNameRejection(String entry) {
        if (!entry.startsWith("/") && !entry.startsWith("~/")) {
            return "'%s' is not an absolute folder: start it with / or ~/".formatted(entry);
        }
        return entry.chars().anyMatch(Character::isISOControl) || entry.contains("\"") || entry.contains("\\")
                ? "'%s' has a quote, a backslash or a control character".formatted(entry) : null;
    }

    /** A folder on a custom agent's list ({@link AgentFolders}): its real path, or why it is not opened. */
    record JudgedFolder(@Nullable Path real, @Nullable String refusal) {
        private static JudgedFolder refused(String reason) {
            return new JudgedFolder(null, reason);
        }
    }

    /**
     * Whether a custom agent can be given the folder {@code entry} names (JF-1684). Never one that is, lies in or holds a
     * folder JClaw runs from or keeps its own files in, the agents' workspaces, the shared skills or a
     * {@link #homeSecrets home secret}, whether or not that secret is there yet. Nor one behind a link: an agent that may
     * change the folder the link is in would choose what it is given next.
     */
    static JudgedFolder judgeAgentFolder(String entry, String home) {
        var misnamed = folderNameRejection(entry);
        if (misnamed != null) return JudgedFolder.refused(misnamed);
        var expanded = expandHome(entry, home);
        var folder = expanded == null ? null : Allowance.of(expanded, home);
        if (folder == null || !Files.isDirectory(folder.real())) {
            return JudgedFolder.refused("There is no folder at '%s'.".formatted(entry));
        }
        var real = folder.real();
        if (folder.linked()) {
            return JudgedFolder.refused("'%s' leads through a link to %s. Add that folder instead.".formatted(entry, real));
        }
        for (var name : DENY_READ_HOME) {
            var secret = Way.to(Objects.requireNonNull(SandboxHiddenRoots.lexical(absHome(home, name))));
            var how = placeOf(real, secret);
            if (how != null) {
                return JudgedFolder.refused("'%s' %s %s, a place for secrets that no agent's command may read."
                        .formatted(entry, how, secret.written()));
            }
        }
        // The program last: the whole install counts as it, and a folder named in it says more.
        var own = Stream.of(customAgentHiddenRoots(), JavaRuntimeService.runtimeFolders(), OwnFolders.program())
                .flatMap(List::stream).distinct().map(Way::to).toList();
        for (var place : own) {
            var how = placeOf(real, place);
            if (how != null) {
                return JudgedFolder.refused("'%s' %s %s, which JClaw keeps for itself.".formatted(entry, how, place.written()));
            }
        }
        return new JudgedFolder(real, null);
    }

    private static @Nullable String placeOf(Path folder, Way place) {
        if (isSame(folder, place.real()) || isSame(folder, place.written())) return "is";
        return isIn(folder, place.real()) || isIn(folder, place.written()) ? "lies in" : place.heldBy(folder);
    }

    /** Why one {@link #HOME_READS_KEY} entry is refused, or null when it is a folder strictly below {@code home}. */
    static @Nullable String homeReadsRejection(String entry, String home) {
        var misnamed = folderNameRejection(entry);
        if (misnamed != null) return misnamed;
        var homePath = SandboxHiddenRoots.lexical(home);
        var expanded = expandHome(entry, home);
        var path = expanded == null ? null : SandboxHiddenRoots.lexical(expanded);
        if (homePath == null || path == null || !strictlyBelow(path, homePath)) {
            return "'%s' is not a folder inside your home folder (%s)".formatted(entry, home);
        }
        return DENY_READ_HOME.stream().filter(secret -> path.startsWith(homePath.resolve(secret))).findFirst()
                .map(secret -> "'%s' is inside %s, which sandboxed commands never read".formatted(entry, "~/" + secret))
                .orElse(null);
    }

    /**
     * The refusal for a write of {@code value} to one of the sandbox keys, or null when the key is none of
     * them or the value is one its reader understands as intended.
     */
    public static @Nullable String rejectionFor(String key, @Nullable String value) {
        if (key.equals(HOME_READS_KEY)) {
            if (value == null || value.isBlank()) return null;
            var home = System.getProperty("user.home", "");
            for (var entry : value.split(",")) {
                var rejected = entry.isBlank() ? null : homeReadsRejection(entry.strip(), home);
                if (rejected != null) return key + ": " + rejected + ".";
            }
            return null;
        }
        if (!key.equals(SHELL_SANDBOX_KEY) && !key.equals(ACP_SANDBOX_KEY) && !key.equals(SHELL_NETWORK_KEY)) {
            return null;
        }
        if (value == null || value.isBlank()) return null;
        var v = value.strip();
        if (key.equals(SHELL_NETWORK_KEY)) {
            return v.equalsIgnoreCase("allow") || v.equalsIgnoreCase("deny")
                    ? null
                    : key + " must be 'allow' or 'deny' (any case); blank means allow.";
        }
        if (v.equalsIgnoreCase("false") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("untrusted")) {
            return null;
        }
        return key + " must be 'false', 'untrusted' or 'true' (any case); blank means off.";
    }

    /** Why {@code sandbox-exec} is unusable, or null when it is on PATH. */
    private static @Nullable String missingSandboxExec() {
        var program = SANDBOX_PROGRAM_FOR_TEST.isBound() ? SANDBOX_PROGRAM_FOR_TEST.get().toString() : SANDBOX_EXEC;
        var probe = ExecutableProbeSupport.probeOnPath(program, "-p", "harness-sandbox", "");
        // sandbox-exec has no --version and exits non-zero on a bare -p, so only its absence is fatal.
        return probe.missing() ? probe.reason() : null;
    }

    private static void requireBinary(String binary, String configKey) {
        var failure = binary.equals(BWRAP) ? bwrapLaunchFailure() : missingSandboxExec();
        if (failure != null) {
            throw new SandboxUnavailableException(
                    ("%s is enabled but '%s' is not available (%s). On WSL2 this often "
                            + "means unprivileged user namespaces are disabled (kernel.unprivileged_userns_clone). "
                            + "Install/enable it or disable the sandbox — the run is aborted rather than launched "
                            + "unsandboxed.").formatted(configKey, binary, failure));
        }
    }

    private static List<String> macos(List<String> argv, Allowance session, Allowances allowances, String configKey,
                                      ProgramLock programs) {
        // Only a harness declares sockets: the Main Agent's confined shell gets none (the operator's ruling, JF-682).
        var sockets = configKey.equals(ACP_SANDBOX_KEY) ? declaredSockets(allowances) : List.<Path>of();
        var denyNetwork = deniesNetwork(configKey);
        var folders = macUserFolders();
        // Under network deny no socket takes the run's connection, so its JVMs need no folder of their own.
        if (!denyNetwork) {
            var unstartable = assignmentCommandRejection(argv);
            if (unstartable != null) throw new SandboxUnavailableException(unstartable);
        }
        var attach = denyNetwork ? null : newAttachFolder(folders);
        var profile = keyConfinedMacosProfile(session, allowances, SandboxHiddenRoots.confined(), denyNetwork,
                sockets, folders, attach, ProcessHandle.current().pid(), programs);
        return sandboxExec(profile + macTrustFolderReadOnly() + macOwnLinksStayInPlace(), attach, argv);
    }

    /** Why {@code argv} cannot start behind {@code /usr/bin/env}, or null when it can. */
    private static @Nullable String assignmentCommandRejection(List<String> argv) {
        // env reads a leading NAME=value as an assignment, so it would run the next argument instead.
        return !argv.isEmpty() && argv.getFirst().indexOf('=') >= 0
                ? "sandbox: a command whose name holds '=' cannot be started confined: " + argv : null;
    }

    /** {@code argv} under {@code sandbox-exec} with {@code profile}, its JVMs binding in {@code attach} when it has one. */
    private static List<String> sandboxExec(String profile, @Nullable String attach, List<String> argv) {
        return sandboxExec(profile, attach, List.of(), argv);
    }

    /** {@link #sandboxExec(String, String, List)} with {@code env}, {@code NAME=value} each, set after the attach folder's. */
    private static List<String> sandboxExec(String profile, @Nullable String attach, List<String> env, List<String> argv) {
        var out = new ArrayList<String>();
        out.add(SANDBOX_EXEC);
        out.add("-p");
        out.add(profile);
        if (attach != null) {
            // After the caller's environment, so no env the model passes moves the run's JVMs out of their folder.
            out.add("/usr/bin/env");
            out.add(MAC_USER_DIR_SUFFIX_ENV + "=" + attach);
            out.addAll(env);
        }
        out.addAll(argv);
        return List.copyOf(out);
    }

    /**
     * The three folders macOS gives the operator's user, at their real paths, which is how Seatbelt matches them:
     * {@code getconf DARWIN_USER_DIR}, {@code DARWIN_USER_TEMP_DIR} and {@code DARWIN_USER_CACHE_DIR}, which print
     * them without any {@link #MAC_USER_DIR_SUFFIX_ENV} (measured). Not {@code java.io.tmpdir}, which a
     * {@code -Djava.io.tmpdir} moves while HotSpot, {@code jcmd} and libSystem keep to the temp folder.
     */
    public record MacUserFolders(Path user, Path temp, Path cache) {}

    /** {@link MacUserFolders} of this host, refused when macOS names none of them. */
    public static MacUserFolders macUserFolders() {
        var known = macUserFolders;
        if (known == null) {
            known = new MacUserFolders(darwinFolder("DARWIN_USER_DIR"), darwinFolder("DARWIN_USER_TEMP_DIR"),
                    darwinFolder("DARWIN_USER_CACHE_DIR"));
            macUserFolders = known;
        }
        return known;
    }

    private static Path darwinFolder(String variable) {
        try {
            var process = new ProcessBuilder(GETCONF, variable).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            // Waited for before the read: the one line getconf prints fits in the pipe, and a hung getconf is not read.
            if (!process.waitFor(Duration.ofSeconds(10))) {
                process.destroyForcibly();
                throw new IOException("getconf did not exit within 10 s");
            }
            var printed = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            var folder = SandboxHiddenRoots.lexical(printed);
            if (process.exitValue() != 0 || folder == null || !folder.isAbsolute()) {
                throw new IOException("getconf exited %d, printing '%s'".formatted(process.exitValue(), printed));
            }
            return folder.toRealPath();
        } catch (IOException e) {
            throw new SandboxUnavailableException("sandbox: macOS names no %s folder: %s".formatted(variable, e.getMessage()));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new SandboxUnavailableException("sandbox: interrupted while asking macOS for its " + variable + " folder");
        }
    }

    /**
     * Makes one run's folders and returns their name, {@code jclaw-<16 random hex digits>}, the
     * {@link #MAC_USER_DIR_SUFFIX_ENV} the run starts with: an empty mode-700 folder in the temp folder, where its JVMs
     * bind their attach sockets and keep {@code java.io.tmpdir}, and in the cache and user folders a link to the
     * folder it stands in, so the run's compilers keep the operator's warm caches (a hello-world {@code swiftc} took
     * 22 s and wrote 16 MB into an empty folder of its own, 0.2 s through the link; measured). All three are made before
     * the run starts: libSystem makes a missing one itself, flagged {@code sunlnk} and {@code com.apple.rootless},
     * which even the operator's {@code rmdir} cannot remove (measured), and the profile refuses to remove or replace
     * one already at its name, where a run could move another folder to a name still free. A random name is one no run
     * can make anything at beforehand.
     */
    public static String newAttachFolder(MacUserFolders folders) {
        var bytes = new byte[8];
        ATTACH_FOLDER_NAMES.nextBytes(bytes);
        var name = "jclaw-" + HexFormat.of().formatHex(bytes);
        try {
            Files.createDirectory(folders.temp().resolve(name),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            for (var shared : List.of(folders.cache(), folders.user())) {
                var link = shared.resolve(name);
                Files.createSymbolicLink(link, link.getFileSystem().getPath("."));
            }
        } catch (IOException e) {
            removeAttachFolders(folders, name);
            throw new SandboxUnavailableException("sandbox: the run's folders could not be made in %s: %s"
                    .formatted(folders.temp(), e.getMessage()));
        }
        var made = ATTACH_FOLDERS_MADE_FOR_TEST.get();
        if (made != null) made.add(name);
        sweepAttachFoldersHourly(folders);
        return name;
    }

    /**
     * Test seam: {@link #newAttachFolder} adds each name it makes to {@code into}, so a test class removes its runs'
     * folders with {@link #removeAttachFolders} once they end; null stops it. Process-global, so a class sets it
     * before its first wrap and clears it in its teardown.
     */
    public static void recordAttachFoldersForTest(@Nullable List<String> into) {
        ATTACH_FOLDERS_MADE_FOR_TEST.set(into);
    }

    /**
     * Removes the run folders {@code name} names, when the run left nothing in its temp folder but an empty
     * {@code hsperfdata_<user>} folder: a JVM of the run still alive keeps its perf data file there. The links go only
     * with that folder, or once it is gone. Removing them while a process of the run may still start another is what
     * {@link #ATTACH_FOLDER_LIFETIME} guards: libSystem would make a missing one again as a folder the operator cannot
     * remove. Deletes no link's target and follows none: what a run left there is never walked.
     *
     * @return whether no folder or link of that name is left
     */
    public static boolean removeAttachFolders(MacUserFolders folders, String name) {
        if (!MAC_RUN_FOLDER_NAME.matcher(name).matches()) throw new IllegalArgumentException("not a run's folder: " + name);
        var temp = folders.temp().resolve(name);
        try {
            if (Files.isDirectory(temp, LinkOption.NOFOLLOW_LINKS)) {
                try (var entries = Files.newDirectoryStream(temp, "hsperfdata_*")) {
                    for (var perfData : entries) Files.delete(perfData);
                }
            }
            Files.deleteIfExists(temp);
            for (var shared : List.of(folders.cache(), folders.user())) {
                var link = shared.resolve(name);
                if (Files.isSymbolicLink(link)) Files.delete(link);
            }
        } catch (IOException | DirectoryIteratorException _) {
            return false;
        }
        return !Files.exists(temp, LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(folders.cache().resolve(name), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(folders.user().resolve(name), LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * {@link #removeAttachFolders} for each run whose folders changed last before {@code cutoff}, in the temp folder,
     * its {@code hsperfdata_<user>} folder, or, once it is gone, the links: what a run that ran that long ago left
     * behind. A folder still holding a file stays for dirhelper, as it would have stayed in the shared temp folder.
     *
     * @return the names removed, sorted
     */
    public static List<String> sweepAttachFolders(MacUserFolders folders, Instant cutoff) {
        var names = new TreeSet<String>();
        for (var shared : List.of(folders.temp(), folders.cache(), folders.user())) {
            try (var entries = Files.newDirectoryStream(shared, "jclaw-*")) {
                for (var entry : entries) {
                    var name = entry.getFileName().toString();
                    if (MAC_RUN_FOLDER_NAME.matcher(name).matches()) names.add(name);
                }
            } catch (IOException | DirectoryIteratorException _) {
                // A folder that cannot be listed holds nothing this sweep can remove.
            }
        }
        var removed = new ArrayList<String>();
        for (var name : names) {
            if (lastChanged(folders, name).isBefore(cutoff) && removeAttachFolders(folders, name)) removed.add(name);
        }
        return removed;
    }

    private static Instant lastChanged(MacUserFolders folders, String name) {
        var temp = folders.temp().resolve(name);
        var places = new ArrayList<Path>();
        if (Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) {
            places.add(temp);
            try (var entries = Files.newDirectoryStream(temp, "hsperfdata_*")) {
                entries.forEach(places::add);
            } catch (IOException | DirectoryIteratorException _) {
                // Not a folder, or not one this user can list: its own time is all there is.
            }
        } else {
            places.add(folders.cache().resolve(name));
            places.add(folders.user().resolve(name));
        }
        var last = Instant.MIN;
        for (var place : places) {
            try {
                var changed = Files.getLastModifiedTime(place, LinkOption.NOFOLLOW_LINKS).toInstant();
                if (changed.isAfter(last)) last = changed;
            } catch (IOException _) {
                // Gone already.
            }
        }
        return last;
    }

    /** {@link #sweepAttachFolders} on a thread of its own, at most once an hour, so no wrap waits for it. */
    private static void sweepAttachFoldersHourly(MacUserFolders folders) {
        var now = System.nanoTime();
        var next = NEXT_ATTACH_FOLDER_SWEEP.get();
        if (now - next < 0 || !NEXT_ATTACH_FOLDER_SWEEP.compareAndSet(next, now + ATTACH_FOLDER_SWEEP_INTERVAL.toNanos())) {
            return;
        }
        // The clock is read on the new thread, where no test's frozen clock is bound: a cutoff from one could remove
        // the folders of runs still going.
        Thread.ofVirtual().name("sandbox-run-folder-sweep")
                .start(() -> sweepAttachFolders(folders, AppClock.now().minus(ATTACH_FOLDER_LIFETIME)));
    }

    /** {@link #macosProfile(File, List, String, List, boolean, List)} with {@code $HOME} readable. */
    public static String macosProfile(File writeRoot, List<String> allowances, String home, List<Path> hidden,
                                      boolean denyNetwork) {
        return macosProfile(writeRoot, allowances, home, hidden, denyNetwork, null);
    }

    /**
     * The Seatbelt profile, public so a test can pin its rule order on any host. Among rules that name
     * operations by wildcard ({@code file-read*}, {@code file-write*}) the last that matches wins, but a
     * rule naming one operation, such as {@code file-read-metadata} or {@code file-read-data}, outranks a
     * {@code file-read*} rule whatever their order (measured, JF-561). So each {@code hidden} root is
     * denied after every write grant (hiding it even inside a grant above it), with every folder above it kept where
     * it is ({@link #macStayInPlace}, JF-1574), a grant beneath one is reopened after that, and the {@code $HOME} secrets
     * come last so no reopen can reach them.
     *
     * <p>A write root reopened beneath a hidden root brings the metadata of the folders from that root down to it,
     * so a {@code stat} of them works, which BSD {@code mkdir -p} needs (JF-561, JF-598).
     *
     * @param homeReads null keeps {@code $HOME} readable. Otherwise {@code $HOME} is denied for reading
     *                  after the write grants, then the write root and these directories are reopened, and
     *                  {@code $HOME} and each directory between it and a reopen get their metadata back too; only
     *                  the write root is reopened beneath a hidden root.
     */
    public static String macosProfile(File writeRoot, List<String> allowances, String home, List<Path> hidden,
                                      boolean denyNetwork, @Nullable List<String> homeReads) {
        return macosProfile(Allowance.writeRoot(writeRoot), Allowances.of(allowances, home), hidden, denyNetwork, homeReads);
    }

    private static String macosProfile(Allowance writeRoot, Allowances allowances, List<Path> hidden, boolean denyNetwork,
                                       @Nullable List<String> homeReads) {
        var home = allowances.home();
        var sb = new StringBuilder("(version 1)\n(allow default)\n");
        if (denyNetwork) sb.append("(deny network*)\n");
        sb.append(rule("deny", MAC_ANY_CHANGE, "/"));
        sb.append(writeAllow(writeRoot.written()));
        for (var temp : MAC_SHARED_TEMP) {
            sb.append(writeAllow(temp));
        }
        sb.append(writeAllow("/dev"));
        var opened = allowances.opened(writeRoot, hidden);
        // As written, never where a link leads: a run that swapped its state for one would choose what the next writes.
        for (var a : opened) sb.append(writeAllow(a.written()));
        for (var f : allowances.folders()) {
            if (f.change()) sb.append(writeAllow(f.path().toString()));
        }
        var metadata = homeReads == null ? new LinkedHashSet<String>()
                : appendHiddenHome(sb, writeRoot.written(), home, homeReads);
        for (var root : hidden) {
            sb.append(rule("deny", "file-read* file-write*", root.toString()));
        }
        sb.append(macStayInPlace(List.of(), hidden));
        var reopened = SandboxHiddenRoots.beneath(writeRoot.real(), hidden);
        if (reopened != null) {
            sb.append(rule("allow", "file-read* file-write*", reopened.toString()));
            appendHiddenAncestorsMetadata(sb, reopened, hidden, metadata);
        }
        for (var a : homeReads == null ? opened : List.<Allowance>of()) {
            if (SandboxHiddenRoots.beneath(a.real(), hidden) == null) continue;
            sb.append(rule("allow", "file-read* file-write*", a.real().toString()));
        }
        for (var s : DENY_READ_HOME) {
            sb.append(rule("deny", "file-read*", absHome(home, s)));
        }
        return sb.append(macFoldersAboveStayUncloned(withHomeSecrets(hidden, home))).toString();
    }

    /**
     * The Seatbelt profile of a run {@link #ACP_SANDBOX_KEY} or {@link #SHELL_SANDBOX_KEY} confines, public so a test
     * can pin its text on any host: {@link #macosProfile(File, List, String, List, boolean)}, then the local services
     * outside the sandbox refused, then, last so that no grant outranks them, screen's folders
     * ({@link #MAC_DENY_SCREEN_FOLDERS}), LaunchServices, every signal to a process outside the run and JClaw's own
     * attach socket, as for the Main Agent's fence ({@link #mainFenceMacosProfile}). An
     * attached client could read from JClaw's memory what the hidden folders hide, SIGQUIT is the first step of an
     * attach, and an app LaunchServices starts runs unconfined as the operator, so {@code open} is refused as for a
     * custom agent, which also keeps a harness from opening a browser (the operator's ruling, JF-695).
     *
     * <p>With the network, a Unix socket takes the run's connection only at mDNSResponder's path, which name
     * resolution goes through, at each of {@code declaredSockets}, the operator's ruling (JF-682): denied but for the
     * sockets a harness declares, and at the attach socket of a JVM the run started, which binds in its own folder
     * ({@link #newAttachFolder}). A JVM outside the run binds elsewhere, so it takes no connection even with its
     * listener up, nor does JClaw's new JVM after a restart (JF-695). Under {@code denyNetwork} the one network rule
     * already refuses every socket. Under either setting the rename rules stay ({@link #macAttachSocketsStayInPlace}),
     * and neither a declared socket nor a folder above it may be renamed or removed: the run may write where it lies,
     * and could otherwise move its folder away and put another holding a socket of that name in its place (measured).
     * Unlike a custom agent's run this one gets no socket in its write root: its temp folder is the shared one, whose
     * folders it may move into the write root.
     *
     * @param declaredSockets {@link #declaredSockets}, at their real paths, which is how Seatbelt matches them
     * @param folders         the user's folders, each of letters, digits and {@code /._-} alone, as the regex rules
     *                        name them
     * @param attachName      the run's {@link #newAttachFolder}, given exactly when the network is
     * @param jvmPid          JClaw's own process
     */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    public static String keyConfinedMacosProfile(File writeRoot, List<String> allowances, String home, List<Path> hidden,
                                                 boolean denyNetwork, List<Path> declaredSockets, MacUserFolders folders,
                                                 @Nullable String attachName, long jvmPid) {
        return keyConfinedMacosProfile(writeRoot, allowances, home, hidden, denyNetwork, declaredSockets, folders,
                attachName, jvmPid, ProgramLock.NONE);
    }

    /**
     * {@link #keyConfinedMacosProfile(File, List, String, List, boolean, List, MacUserFolders, String, long)} with
     * {@code programs} locked after its write grants, as the Main Agent's fence locks them ({@link #macProgramLock}):
     * every path, since besides the write root the run writes the shared temp folders (JF-791).
     */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    public static String keyConfinedMacosProfile(File writeRoot, List<String> allowances, String home, List<Path> hidden,
                                                 boolean denyNetwork, List<Path> declaredSockets, MacUserFolders folders,
                                                 @Nullable String attachName, long jvmPid, ProgramLock programs) {
        return keyConfinedMacosProfile(Allowance.writeRoot(writeRoot), Allowances.of(allowances, home), hidden, denyNetwork,
                declaredSockets, folders, attachName, jvmPid, programs);
    }

    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    private static String keyConfinedMacosProfile(Allowance writeRoot, Allowances allowances, List<Path> hidden,
                                                  boolean denyNetwork, List<Path> declaredSockets, MacUserFolders folders,
                                                  @Nullable String attachName, long jvmPid, ProgramLock programs) {
        var unnameable = macFolderRejection(folders);
        if (unnameable != null) throw new SandboxUnavailableException(unnameable);
        if ((attachName == null) != denyNetwork || (attachName != null && !MAC_RUN_FOLDER_NAME.matcher(attachName).matches())) {
            throw new IllegalArgumentException("a run's own folder is named jclaw- and 16 hex digits, with the network alone: "
                    + attachName);
        }
        var ownSockets = attachName == null ? null : regexOf(folders.temp()) + "/" + attachName + "/\\.java_pid[0-9]+";
        var sb = new StringBuilder(macosProfile(writeRoot, allowances, hidden, denyNetwork, null));
        if (ownSockets != null) {
            sb.append(MAC_DENY_UNIX_SOCKETS).append(socketAllow("path-literal", MAC_MDNS_SOCKET))
                    .append("(allow network-outbound (remote unix-socket (regex #\"^").append(ownSockets).append("$\")))\n");
        }
        sb.append(macAttachSocketsStayInPlace(ownSockets, folders));
        if (!denyNetwork) {
            for (var socket : declaredSockets) {
                sb.append(socketAllow("path-literal", socket.toString())).append("(deny file-write-unlink (require-any");
                appendSelfAndAncestors(sb, socket);
                sb.append("))\n");
            }
        }
        return sb.append(macProgramLock(programs)).append(MAC_DENY_SCREEN_FOLDERS).append(MAC_DENY_LAUNCH_SERVICES)
                .append(MAC_DENY_SIGNALS_OUTSIDE).append(macDenyOwnJvmAttach(jvmPid)).toString();
    }

    /** Why {@link #keyConfinedMacosProfile}'s rules cannot name one of {@code folders}, or null when they name each. */
    private static @Nullable String macFolderRejection(MacUserFolders folders) {
        for (var folder : List.of(folders.temp(), folders.cache(), folders.user())) {
            var named = folder.toString();
            // The regex rules name the string and the literals its path, so both must name the one folder libSystem uses.
            if (folder.getParent() == null || !folder.isAbsolute() || !folder.equals(folder.normalize())
                    || !MAC_ATTACH_FOLDER_CHARS.matcher(named).matches()) {
                return "sandbox: the folder %s is not a path the profile can name".formatted(named);
            }
        }
        return null;
    }

    /**
     * What keeps another socket out of a run's attach folder, whose sockets alone its attach allow names. No socket but
     * the attach socket of a JVM the run started may be renamed or hard linked, so none can take a name there, and
     * Seatbelt judges a hard link by its source (measured, JF-682): a folder holding one may still move, but the socket
     * keeps its own. HotSpot binds the socket as {@code .java_pid<pid>.tmp}, renames it and unlinks it at exit. Nor may
     * any run's folder ({@link #newAttachFolder}'s names, a link in the cache and user folders) or a folder above one
     * be renamed, removed or replaced: else a run could put another folder at its name, one holding a JVM's socket, or
     * have libSystem make a missing one the operator cannot remove. Written under either network setting, as a run
     * under {@code shell.sandbox.network=deny} writes to the same temp folder as the runs that have the network, and
     * sees their folders there; with no folder of its own, it may rename or link no socket at all. The cost is that a
     * run cannot remove a socket file it made.
     *
     * @param ownSockets the regex of the attach sockets in the run's own folder, unanchored, or null without one
     */
    private static String macAttachSocketsStayInPlace(@Nullable String ownSockets, MacUserFolders folders) {
        var sb = new StringBuilder(ownSockets == null
                ? "(deny file-write-unlink file-link (vnode-type SOCKET))\n"
                : "(deny file-write-unlink file-link (require-all (vnode-type SOCKET) (require-not (regex #\"^" + ownSockets
                        + "(\\.tmp)?$\"))))\n");
        sb.append("(deny file-write-unlink (require-any");
        var shared = List.of(folders.temp(), folders.cache(), folders.user());
        for (var folder : shared) sb.append(" (regex #\"^").append(regexOf(folder)).append("/jclaw-[0-9a-f]+$\")");
        var literals = new LinkedHashSet<String>();
        for (var folder : shared) {
            for (var p = folder; p.getParent() != null; p = p.getParent()) literals.add(p.toString());
        }
        for (var literal : literals) sb.append(" (literal \"").append(escapeSeatbelt(literal)).append("\")");
        return sb.append("))\n").toString();
    }

    /** A folder {@link #MAC_ATTACH_FOLDER_CHARS} admits, as a regex rule names it. */
    private static String regexOf(Path folder) {
        return folder.toString().replace(".", "\\.");
    }

    /**
     * Refuses to clone a folder above one of {@code hidden}: a clone holds all its folder does, and Seatbelt judges it by
     * that folder's path alone. {@code file-clone} is no part of {@code file*}, so no grant reopens it whatever the order
     * (measured on macOS 27.3). It names these folders, not every folder, since {@code uv sync} and {@code bun install}
     * clone whole folders out of their caches and fail where they may not (measured, uv 0.9.9 and bun 1.3.14).
     */
    private static String macFoldersAboveStayUncloned(List<Path> hidden) {
        var above = foldersAbove(hidden);
        // With no folder named, the rule would refuse every clone.
        if (above.isEmpty()) return "";
        var sb = new StringBuilder("(deny file-clone");
        for (var folder : above) sb.append(" (literal \"").append(escapeSeatbelt(folder.toString())).append("\")");
        return sb.append(")\n").toString();
    }

    /** Each folder above one of {@code paths}, once and in path order, but for the root, which no process clones or moves. */
    private static SortedSet<Path> foldersAbove(List<Path> paths) {
        var above = new TreeSet<Path>();
        for (var path : paths) {
            for (var p = path.getParent(); p != null && p.getParent() != null; p = p.getParent()) above.add(p);
        }
        return above;
    }

    /** {@code places} and {@link #foldersAbove} them. */
    private static SortedSet<Path> withFoldersAbove(List<Path> places) {
        var all = foldersAbove(places);
        all.addAll(places);
        return all;
    }

    /** {@code hidden} and the {@link #DENY_READ_HOME} secrets, as a profile that hides both names them. */
    private static List<Path> withHomeSecrets(List<Path> hidden, String home) {
        var secrets = DENY_READ_HOME.stream()
                .map(s -> Objects.requireNonNull(SandboxHiddenRoots.lexical(absHome(home, s))));
        return Stream.concat(hidden.stream(), secrets).toList();
    }

    private static void appendSelfAndAncestors(StringBuilder sb, Path path) {
        for (var p = path; p.getParent() != null; p = p.getParent()) {
            sb.append(" (literal \"").append(escapeSeatbelt(p.toString())).append("\")");
        }
    }

    /**
     * The entries of a harness's {@code allowances} that are Unix sockets as the run starts, at their real paths, once
     * each: the sockets it declares. A folder or file it declares is its state, and an entry that is not a socket file
     * as the run starts declares none; a socket file nothing listens at any longer still counts.
     */
    public static List<Path> declaredSockets(List<String> allowances, String home) {
        return declaredSockets(Allowances.of(allowances, home));
    }

    private static List<Path> declaredSockets(Allowances allowances) {
        return allowances.all().stream().map(Allowance::real).filter(HarnessSandbox::isSocket).distinct().toList();
    }

    private static boolean isSocket(Path path) {
        try {
            return UnixFileType.of(path) == UnixFileType.SOCKET;
        } catch (IOException | UnsupportedOperationException _) {
            return false;
        }
    }

    /**
     * JClaw's own attach socket, {@code .java_pid<jvmPid>}, taking no connection, and no rename, unlink or hard link
     * that would give it a name the rule misses. Any other JVM's socket is left alone.
     */
    private static String macDenyOwnJvmAttach(long jvmPid) {
        return "(deny network-outbound file-write* file-link (regex #\"/\\.java_pid" + jvmPid + "$\"))\n";
    }

    /**
     * A custom agent's Seatbelt profile, public so a test can pin its text on any host: {@code $HOME} hidden
     * except the write root and {@code homeReads} (the {@code $HOME} directories on JClaw's own PATH and in
     * {@link #HOME_READS_KEY}, {@link #homeReadReopens}), then the local services outside the sandbox refused, and
     * last, where no grant outranks them, screen's folders ({@link #MAC_DENY_SCREEN_FOLDERS}), LaunchServices, every
     * signal to a process outside the run and the JVM attach socket.
     *
     * <p>A service that runs unconfined as the operator acts outside the sandbox for whoever connects: a
     * container runtime mounts any host folder. So with the network, a Unix socket takes the run's connection
     * only under the write root, under {@code ownTemp} and at mDNSResponder's path. Under {@code denyNetwork}
     * the one network rule already refuses every socket, and an allow after it would reopen one.
     * {@link #sharedTempStaysInPlace} keeps the sockets of the shared temp folders out of those two folders
     * under either setting, so none is waiting there when the network is allowed again.
     *
     * @param ownTemp {@link #customAgentTempDir} with the symlinks above it resolved, which is how Seatbelt
     *                matches it
     */
    public static String customAgentMacosProfile(File writeRoot, String home, List<Path> hidden,
                                                 boolean denyNetwork, List<String> homeReads, String ownTemp) {
        return customAgentMacosProfile(writeRoot, home, hidden, denyNetwork, homeReads, ownTemp, ProgramLock.NONE);
    }

    /**
     * {@link #customAgentMacosProfile(File, String, List, boolean, List, String)} with {@code programs} locked after
     * its write grants, as {@link #keyConfinedMacosProfile(File, List, String, List, boolean, List, MacUserFolders,
     * String, long, ProgramLock)} locks them (JF-791).
     */
    public static String customAgentMacosProfile(File writeRoot, String home, List<Path> hidden, boolean denyNetwork,
                                                 List<String> homeReads, String ownTemp, ProgramLock programs) {
        return customAgentMacosProfile(Allowance.writeRoot(writeRoot), Allowances.of(List.of(), home), hidden, denyNetwork,
                homeReads, ownTemp, programs);
    }

    private static String customAgentMacosProfile(Allowance writeRoot, Allowances allowances, List<Path> hidden,
                                                  boolean denyNetwork, List<String> homeReads, String ownTemp,
                                                  ProgramLock programs) {
        var reads = Stream.concat(homeReads.stream(), allowances.folders().stream().map(f -> f.path().toString())).toList();
        var changeable = allowances.folders().stream().filter(AgentFolders.Folder::change).map(AgentFolders.Folder::path)
                .toList();
        var sockets = denyNetwork ? "" : MAC_DENY_UNIX_SOCKETS
                + socketAllow("subpath", writeRoot.written())
                + socketAllow("subpath", ownTemp)
                + socketAllow("path-literal", MAC_MDNS_SOCKET);
        return macosProfile(writeRoot, allowances, hidden, denyNetwork, reads)
                + sockets + sharedTempStaysInPlace(writeRoot.written(), ownTemp)
                + builtInSkillsReadOnly(writeRoot.real())
                // The run could otherwise put a link where the folder is, for a call that has just judged it.
                + macStayInPlace(changeable, List.of())
                + macProgramLock(programs)
                + MAC_DENY_SCREEN_FOLDERS + MAC_DENY_LAUNCH_SERVICES + MAC_DENY_SIGNALS_OUTSIDE + MAC_DENY_JVM_ATTACH;
    }

    /**
     * A custom agent's copies of the built-in skills ({@link BuiltInSkills}) under {@code writeRoot}, which its run may
     * read but not change (JF-392), canonical as Seatbelt and bwrap match them. On Linux each that is there is a read-only
     * bind after the write root's.
     */
    public static List<String> builtInSkillFolders(File writeRoot) {
        return builtInSkillFolders(SandboxHiddenRoots.canonical(writeRoot.toPath()));
    }

    /** {@link #builtInSkillFolders(File)} in a write root already resolved, so a link put there since names no other. */
    private static List<String> builtInSkillFolders(Path root) {
        var skills = root.resolve("skills");
        return BuiltInSkills.NAMES.stream().map(name -> skills.resolve(name).toString()).toList();
    }

    /**
     * A custom agent's bwrap argv, public so a test can pin it on any host: {@link #linuxArgv} around its workspace, in a
     * user namespace of its own, with {@code extraReads} and each built-in skill that is there bound read-only
     * ({@link Allowances#withBuiltInSkills}) and {@code skills/} bound onto itself ahead of them, but not where the workspace
     * holds a hidden folder: it is not bound back then, and {@code skills/} would show one that lies in it.
     */
    public static List<String> customAgentLinuxArgv(List<String> argv, File writeRoot, List<String> extraReads, String home,
                                                    LinuxLimits limits) {
        return customAgentLinuxArgv(argv, writeRoot, extraReads, List.of(), home, limits);
    }

    /** {@link #customAgentLinuxArgv(List, File, List, String, LinuxLimits)} with {@code folders} open as well (JF-1684). */
    public static List<String> customAgentLinuxArgv(List<String> argv, File writeRoot, List<String> extraReads,
                                                    List<AgentFolders.Folder> folders, String home, LinuxLimits limits) {
        var root = Allowance.writeRoot(writeRoot);
        return customAgentLinuxArgv(argv, root,
                Allowances.of(extraReads, home).withBuiltInSkills(root.real()).withFolders(folders), limits);
    }

    private static List<String> customAgentLinuxArgv(List<String> argv, Allowance writeRoot, Allowances allowances,
                                                     LinuxLimits limits) {
        var root = writeRoot.real();
        var boundBack = limits.hidden().stream().noneMatch(h -> h.startsWith(root));
        return inOwnUserNamespace(linuxArgv(argv, writeRoot, allowances, limits.hidden(), limits.denyNetwork(),
                limits.asRoot(), limits.ownRuntime(), limits.pids(), limits.programs(),
                mounts -> boundBack ? pinSkillsFolder(mounts, root) : mounts));
    }

    /**
     * {@code bwrapArgv} with the write root's {@code skills/} bound onto itself, writable, just before the first built-in
     * skill's read-only bind, or before a folder a program lock pins in it ({@link #confinedLinuxLock}) where that comes
     * first, since a bind of {@code skills/} after it would hide it. The kernel renames or removes no mount point, so the
     * run cannot move {@code skills/} aside: that carried the read-only binds along and left the built-in names free for a
     * folder of the run's own the next time (measured in the container image). With nothing bound in it, it is not pinned.
     */
    private static List<String> pinSkillsFolder(List<String> bwrapArgv, Path root) {
        var skills = root.resolve("skills").toString();
        var builtIns = builtInSkillFolders(root);
        for (int i = 0; i + 1 < bwrapArgv.size(); i++) {
            var flag = bwrapArgv.get(i);
            var path = bwrapArgv.get(i + 1);
            if (("--ro-bind-try".equals(flag) && builtIns.contains(path))
                    || (("--bind".equals(flag) || "--ro-bind".equals(flag))
                            && (path.equals(skills) || path.startsWith(skills + "/")))) {
                var out = new ArrayList<>(bwrapArgv);
                out.addAll(i, List.of("--bind-try", skills, skills));
                return out;
            }
        }
        return bwrapArgv;
    }

    /**
     * Seatbelt matches by path: each built-in skill's folder is denied writes and hard links, since a link elsewhere
     * writes the same file, and neither {@code skills/} nor the write root may be renamed or removed, which would carry
     * a built-in folder out from under its rule.
     */
    private static String builtInSkillsReadOnly(Path root) {
        var sb = new StringBuilder();
        for (var folder : builtInSkillFolders(root)) {
            sb.append(rule("deny", "file-write* file-link", folder));
        }
        for (var dir : List.of(root.resolve("skills"), root)) {
            sb.append("(deny file-write-unlink (literal \"").append(escapeSeatbelt(dir.toString())).append("\"))\n");
        }
        return sb.toString();
    }

    private static String socketAllow(String filter, String path) {
        return "(allow network-outbound (remote unix-socket (" + filter + " \"" + escapeSeatbelt(path) + "\")))\n";
    }

    /**
     * The socket rules go by path, and the run may write to the shared temp folders: a socket there, or a
     * folder holding one, renamed under the write root or {@code ownTemp} would take the run's connection at
     * its new path. So the run renames no socket and no folder in them. Seatbelt has one operation for rename
     * and removal, so it removes none there either; a file it still renames and removes, and whatever is
     * inside the write root and {@code ownTemp} is its own. {@code ownTemp} itself stays, so the run puts
     * nothing else at the name its next profile opens. A hard link needs no rule: under this profile Seatbelt
     * already refuses one from a shared temp folder into either of the two (measured).
     */
    private static String sharedTempStaysInPlace(String writeRoot, String ownTemp) {
        var sb = new StringBuilder("(deny file-write-unlink (require-all (vnode-type DIRECTORY SOCKET) (require-any");
        for (var temp : MAC_SHARED_TEMP) {
            sb.append(' ').append(subpath(temp));
        }
        return sb.append(") (require-not ").append(subpath(writeRoot)).append(") (require-not ").append(subpath(ownTemp))
                .append(")))\n(deny file-write-unlink (literal \"").append(escapeSeatbelt(ownTemp)).append("\"))\n")
                .toString();
    }

    /** Hides {@code $HOME} but for {@code workspace} and {@code homeReads}; returns the folders given their metadata. */
    private static Set<String> appendHiddenHome(StringBuilder sb, String workspace, String home, List<String> homeReads) {
        var homePath = SandboxHiddenRoots.lexical(home);
        if (homePath == null) throw new SandboxUnavailableException("sandbox: the home folder is not a valid path: " + home);
        sb.append(rule("deny", "file-read*", homePath.toString()));
        sb.append(rule("allow", "file-read*", workspace));
        for (var r : homeReads) {
            sb.append(rule("allow", "file-read*", r));
        }
        var metadata = new LinkedHashSet<String>();
        metadata.add(homePath.toString());
        var reopened = new ArrayList<String>();
        reopened.add(workspace);
        reopened.addAll(homeReads);
        for (var r : reopened) {
            var p = SandboxHiddenRoots.lexical(r);
            if (p == null || !strictlyBelow(p, homePath)) continue;
            var between = new ArrayList<String>();
            for (var dir = p.getParent(); dir != null && strictlyBelow(dir, homePath); dir = dir.getParent()) {
                between.addFirst(dir.toString());
            }
            metadata.addAll(between);
        }
        for (var dir : metadata) {
            sb.append(metadataAllow(dir));
        }
        return metadata;
    }

    /**
     * Gives back the metadata of each hidden root {@code reopened} lies beneath and of each folder between that root
     * and it, top first, except those in {@code given}, which it adds to. BSD {@code mkdir -p} {@code stat}s every
     * existing component of an absolute path, so without these a run cannot make a folder inside its own reopened
     * folder where {@link #appendHiddenHome} gave nothing back: outside {@code $HOME} (JF-561), and anywhere in a run
     * that keeps {@code $HOME} readable (JF-598). A metadata rule outranks the hidden root's {@code file-read*} deny
     * whatever their order, and lists nothing.
     */
    private static void appendHiddenAncestorsMetadata(StringBuilder sb, Path reopened, List<Path> hidden,
                                                      Set<String> given) {
        for (var root : hidden) {
            if (!reopened.startsWith(root) || reopened.equals(root)) continue;
            var dirs = new ArrayList<String>();
            for (var dir = reopened.getParent(); dir != null && dir.startsWith(root); dir = dir.getParent()) {
                dirs.addFirst(dir.toString());
            }
            for (var dir : dirs) {
                if (given.add(dir)) sb.append(metadataAllow(dir));
            }
        }
    }

    private static String metadataAllow(String dir) {
        return "(allow file-read-metadata (literal \"" + escapeSeatbelt(dir) + "\"))\n";
    }

    /**
     * The Linux argv for a run confined under {@code configKey}, public so a test can pin the mount
     * order and the network choice on any host. bwrap applies mounts in argument order and a tmpfs
     * over an ancestor hides every earlier bind beneath it, so the {@code $HOME} tmpfs must precede
     * the write-root bind: the workspace lives under {@code $HOME} on every non-container install.
     *
     * <p>The run is in a user namespace, a PID namespace ({@code pids}) and a session of its own, and has the
     * {@code ownRuntime} folders, as a custom agent's is (JF-682): JClaw's pid means nothing in it, the kernel refuses
     * it {@code /proc/<pid>/root} of a process outside, which leads to the host's {@code /tmp} and JClaw's attach socket,
     * and the services that keep their sockets under {@code /run} are out of its reach. A socket an allowance declares
     * is bound back after them, read-only, which still takes a connection.
     */
    public static List<String> linuxArgv(List<String> argv, File writeRoot, List<String> allowances, String configKey,
                                         List<String> ownRuntime, LinuxPids pids) {
        return keyConfinedLinuxArgv(argv, Allowance.writeRoot(writeRoot),
                Allowances.of(allowances, System.getProperty("user.home", "")),
                keyConfinedLimits(configKey, ownRuntime, pids, ProgramLock.NONE));
    }

    private static LinuxLimits keyConfinedLimits(String configKey, List<String> ownRuntime, LinuxPids pids,
                                                 ProgramLock programs) {
        return new LinuxLimits(linuxHiddenRoots(ownSecretFolders(), SandboxHiddenRoots.confined()), deniesNetwork(configKey),
                RUNS_AS_ROOT, ownRuntime, pids, programs);
    }

    /**
     * {@link #linuxArgv(List, File, List, String, List, LinuxPids)} with the programs of {@code limits} locked inside the write
     * root ({@link #confinedLinuxLock}), each folder it pins there made first ({@link #makeMissingPinnedFolders}).
     */
    private static List<String> keyConfinedLinuxArgv(List<String> argv, Allowance writeRoot, Allowances allowances,
                                                     LinuxLimits limits) {
        var hidden = limits.hidden();
        makeMissingPinnedFolders(confinedLinuxLock(limits.programs(), writeRoot, allowances, hidden));
        return inOwnUserNamespace(linuxArgv(argv, writeRoot, allowances, hidden, limits.denyNetwork(), limits.asRoot(),
                limits.ownRuntime(), limits.pids(), limits.programs(),
                mounts -> keepFoldersAboveHiddenOnes(mounts, writeRoot.real(), hidden)));
    }

    /**
     * What a custom agent's run hides beyond {@link SandboxHiddenRoots#confined}: every agent's workspace and the
     * shared skills folder, with its own workspace reopened beneath. The hidden home folder covers both only while
     * JClaw lives inside it, and the container image installs it at {@code /app} with the home folder at
     * {@code /root} (JF-391).
     */
    public static List<Path> customAgentHiddenRoots() {
        return customAgentHiddenRoots(SandboxHiddenRoots.confined(), WorkspaceFiles.workspaceRoot(),
                SkillLoader.globalSkillsPath());
    }

    /** {@link #customAgentHiddenRoots()} for the install given, public so a test can pin it on any host. */
    public static List<Path> customAgentHiddenRoots(List<Path> state, Path workspaceRoot, Path skillsRoot) {
        var roots = new LinkedHashSet<>(state);
        roots.add(SandboxHiddenRoots.canonical(workspaceRoot));
        roots.add(SandboxHiddenRoots.canonical(skillsRoot));
        return List.copyOf(roots);
    }

    /**
     * JClaw's own secret folders, which may not exist yet: the backups, the files skill updates kept, the folder
     * skill copies are built in, and the loosened MCP servers' runner files.
     */
    public static List<Path> ownSecretFolders() {
        return List.of(DatabaseService.backupsDir(), KeptSkillFiles.root(), WorkspaceFiles.skillStagingRoot(),
                WorkspaceFiles.mcpRunnerFilesRoot());
    }

    /**
     * The {@code hidden} roots a tmpfs can cover. bwrap cannot create a mount point under the
     * read-only root, so a missing root hides nothing; each of {@code own} is JClaw's own and is
     * created first, or a backup or kept file written after a long-running harness started would
     * be readable to it.
     *
     * @throws OwnFolderException as {@link #refuseWhereACommandCouldOpen} does
     */
    public static List<Path> linuxHiddenRoots(List<Path> own, List<Path> hidden) {
        for (var dir : own) {
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                refuseWhereACommandCouldOpen(dir, e);
                EventLogger.warn("tool", "Sandbox: could not create " + dir + " to hide it from confined processes",
                        e.toString());
            }
        }
        return present(hidden);
    }

    /**
     * Those of {@code folders}, which a sandbox covers, that are there.
     *
     * @throws OwnFolderException as {@link #refuseWhereACommandCouldOpen} does
     */
    private static List<Path> present(List<Path> folders) {
        var out = new ArrayList<Path>();
        for (var folder : folders) {
            try {
                if (OwnFolders.isThere(folder)) out.add(folder);
            } catch (IOException e) {
                refuseWhereACommandCouldOpen(folder, e);
            }
        }
        return List.copyOf(out);
    }

    /**
     * Refuses to leave {@code folder} uncovered for {@code why}, that JClaw cannot look at it or make it, where a folder above
     * is one JClaw's user may write or open again, as every command runs as that user (JF-1610). Where each is another
     * user's, as above the mount point of a disk that is away, no command gets further than JClaw does.
     *
     * @throws OwnFolderException naming {@code folder} and {@link #whatToChange}
     */
    private static void refuseWhereACommandCouldOpen(Path folder, IOException why) {
        var above = new ArrayList<Path>();
        for (var p = folder.toAbsolutePath().normalize().getParent(); p != null; p = p.getParent()) above.add(p);
        if (above.stream().noneMatch(p -> couldWrite(p, UID))) return;
        throw new OwnFolderException("the sandbox cannot cover %s, a folder of JClaw's own: %s. %s"
                .formatted(folder, why, whatToChange(folder, above, why)));
    }

    /**
     * What the operator changes so that JClaw can look at {@code folder} or make it, without the full stop: what is in the way
     * of it, or the nearest folder {@code above} where that one is closed. {@code chmod} opens a closed folder and no other.
     */
    private static String whatToChange(Path folder, List<Path> above, IOException why) {
        var inTheWay = Stream.concat(Stream.of(folder), above.stream())
                .filter(p -> Files.exists(p, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(p)).findFirst();
        if (inTheWay.isPresent()) {
            var entry = inTheWay.orElseThrow();
            return entry + (Files.isSymbolicLink(entry) ? " is a link that leads to no folder JClaw's user can open. Make it lead"
                    + " to one, or put a folder in its place" : " is not a folder. Put a folder in its place");
        }
        if (!(why instanceof AccessDeniedException)) return "Give it a path where JClaw's user can make and open a folder";
        return "Make %s a folder that JClaw's user can open and write (chmod u+rwx)"
                .formatted(above.stream().filter(Files::exists).findFirst().orElse(folder));
    }

    /**
     * {@link #linuxArgv(List, File, List, String, List, LinuxPids)}'s mounts with the home, hidden roots and network
     * choice given, in JClaw's own namespaces. Each
     * {@code hidden} root gets a tmpfs after the grants outside it, so an ancestor write root
     * cannot re-expose it, and before the grants beneath it. Every grant is bound at its
     * canonical path, where the tmpfs mounts go, so one reached through a symlink cannot show a
     * hidden root at a path its tmpfs does not cover.
     */
    public static List<String> linuxArgv(List<String> argv, File writeRoot, List<String> allowances,
                                         String home, List<Path> hidden, boolean denyNetwork) {
        return linuxArgv(argv, writeRoot, allowances, home, hidden, denyNetwork, RUNS_AS_ROOT);
    }

    /**
     * {@link #linuxArgv(List, File, List, String, List, boolean)} with whether the process runs as root given:
     * a root bwrap gets {@code --unshare-user}, see {@link #BWRAP_PROBE_AS_ROOT}.
     */
    public static List<String> linuxArgv(List<String> argv, File writeRoot, List<String> allowances,
                                         String home, List<Path> hidden, boolean denyNetwork, boolean asRoot) {
        return linuxArgv(argv, writeRoot, allowances, home, hidden, denyNetwork, asRoot, List.of());
    }

    /**
     * {@link #linuxArgv(List, File, List, String, List, boolean, boolean)} with {@code ownRuntime}, the
     * {@link #linuxOwnRuntime} mounts of a confined run. They go before the {@code $HOME} tmpfs, so
     * every grant still lands on top of them.
     */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    public static List<String> linuxArgv(List<String> argv, File writeRoot, List<String> allowances, String home,
                                         List<Path> hidden, boolean denyNetwork, boolean asRoot, List<String> ownRuntime) {
        return linuxArgv(argv, writeRoot, allowances, home, hidden, denyNetwork, asRoot, ownRuntime, LinuxPids.SHARED);
    }

    /**
     * {@link #linuxArgv(List, File, List, String, List, boolean, boolean, List)} with the run's PID namespace
     * given. A run in a namespace of its own is in a session of its own too. {@code --proc /proc} is the
     * namespace's own procfs under {@code --unshare-pid}, and is left out for
     * {@link LinuxPids#OWN_UNDER_OUTER_PROC}, where bwrap could not mount one and would start nothing.
     */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    public static List<String> linuxArgv(List<String> argv, File writeRoot, List<String> allowances, String home,
                                         List<Path> hidden, boolean denyNetwork, boolean asRoot, List<String> ownRuntime,
                                         LinuxPids pids) {
        return linuxArgv(argv, writeRoot, allowances, home, hidden, denyNetwork, asRoot, ownRuntime, pids,
                ProgramLock.NONE);
    }

    /**
     * {@link #linuxArgv(List, File, List, String, List, boolean, boolean, List, LinuxPids)} with the part of
     * {@code programs} the run could change locked ({@link #confinedLinuxLock}, JF-791), as
     * {@link #mainFenceLinuxArgv} locks it: each pinned folder bound onto itself right after the write root's bind, so
     * after the one bind from the host above it and ahead of every mount inside it, outermost first; and each locked
     * path bound read-only after the folders reopened beneath a hidden one, a missing file as {@code /dev/null} and a
     * missing folder as an empty read-only tmpfs, before the {@code $HOME} secrets are hidden again.
     */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    public static List<String> linuxArgv(List<String> argv, File writeRoot, List<String> allowances, String home,
                                         List<Path> hidden, boolean denyNetwork, boolean asRoot, List<String> ownRuntime,
                                         LinuxPids pids, ProgramLock programs) {
        return linuxArgv(argv, Allowance.writeRoot(writeRoot), Allowances.of(allowances, home), hidden, denyNetwork, asRoot,
                ownRuntime, pids, programs, UnaryOperator.identity());
    }

    /** {@code pins} puts the caller's own binds among the mounts: here, so that {@link LockedMountCheck} knows of them. */
    @SuppressWarnings("java:S107") // one sandbox's whole shape, each part resolved by the caller
    private static List<String> linuxArgv(List<String> argv, Allowance writeRoot, Allowances allowances, List<Path> hidden,
                                          boolean denyNetwork, boolean asRoot, List<String> ownRuntime, LinuxPids pids,
                                          ProgramLock programs, UnaryOperator<List<String>> pins) {
        var home = allowances.home();
        var lock = confinedLinuxLock(programs, writeRoot, allowances, hidden);
        refuseUnusableSeals(lock);
        var out = new ArrayList<String>(List.of(BWRAP));
        if (asRoot) out.addAll(ROOT_FLAGS);
        if (denyNetwork) out.add("--unshare-net");
        if (pids != LinuxPids.SHARED) out.addAll(OWN_PIDS_AND_SESSION);
        out.addAll(List.of(
                "--ro-bind", "/", "/",
                "--dev", "/dev",
                "--tmpfs", "/tmp"));
        if (pids != LinuxPids.OWN_UNDER_OUTER_PROC) out.addAll(List.of("--proc", "/proc"));
        out.addAll(ownRuntime);
        // an empty HOME by default; the write root and the harness's own state
        // paths are bound back below (secrets not listed stay absent).
        // At its real path, where every other mount goes: LockedMountCheck finds a mount by the path it was asked for at.
        out.addAll(List.of("--tmpfs", home.isBlank() ? home : SandboxHiddenRoots.canonical(home).toString()));
        var reopened = new ArrayList<String>();
        // rebind the write root read-write over the read-only root
        addBind(out, reopened, "--bind", writeRoot.real(), hidden);
        var opened = allowances.opened(writeRoot, hidden);
        // An allowance that holds one of the agent's folders goes in first, or it would cover that folder read-only.
        var holding = opened.stream()
                .filter(a -> allowances.folders().stream().anyMatch(f -> f.path().startsWith(a.real()))).toList();
        for (var a : holding) addBind(out, reopened, "--ro-bind-try", a.real(), hidden);
        // Ahead of the pins, some of which lie in one: a bind of the folder after them would cover them.
        for (var f : allowances.folders()) addBind(out, reopened, f.change() ? "--bind-try" : "--ro-bind-try", f.path(), hidden);
        var afterWriteRoot = SandboxHiddenRoots.beneath(writeRoot.real(), hidden) != null ? reopened : out;
        for (var pin : lock.pinned()) afterWriteRoot.addAll(programPin(pin, lock));
        for (var a : opened) {
            if (!holding.contains(a)) addBind(out, reopened, "--ro-bind-try", a.real(), hidden);
        }
        for (var root : hidden) {
            out.add("--tmpfs");
            out.add(root.toString());
        }
        out.addAll(reopened);
        out.addAll(lock.locked().stream().flatMap(l -> lockedMount(l).stream()).toList());
        out.addAll(homeSecretMasks(opened, home));
        var whole = new ArrayList<>(pins.apply(out));
        if (pids != LinuxPids.SHARED || lock.binds()) whole.addAll(LockedMountCheck.ahead(whole, lock, ownRuntime));
        whole.addAll(argv);
        return List.copyOf(whole);
    }

    /**
     * The part of {@code lock} a run {@link #linuxArgv} confines to {@code writeRoot} could change, and so binds (JF-791):
     * the paths at or inside the write root, or a folder the operator lets it change ({@link AgentFolders}), the only ones
     * it writes on the host, and each folder there it pins but these themselves, already mount points, unless one is
     * sealed. A locked write root stays locked, and the run then cannot write its own output file (JF-1332). Left out, as
     * {@link MainFence#withPrograms} leaves out a fence's own: a path at, in or holding a hidden folder inside the write
     * root, whose tmpfs a bind from the host would undo; a path
     * in a read-only allowance, already read-only; and all of it where the write root is hidden, held by a hidden folder
     * it is not bound back beneath. Public so a test can pin it on any host.
     */
    public static ProgramLock confinedLinuxLock(ProgramLock lock, File writeRoot, List<String> allowances, String home,
                                                List<Path> hidden) {
        return confinedLinuxLock(lock, Allowance.writeRoot(writeRoot), Allowances.of(allowances, home), hidden);
    }

    /** What of {@code lock} a custom agent's run with {@code folders} open could change, with nothing hidden. */
    public static ProgramLock confinedLinuxLock(ProgramLock lock, File writeRoot, List<AgentFolders.Folder> folders,
                                                String home) {
        return confinedLinuxLock(lock, Allowance.writeRoot(writeRoot), Allowances.of(List.of(), home).withFolders(folders),
                List.of());
    }

    private static ProgramLock confinedLinuxLock(ProgramLock lock, Allowance writeRoot, Allowances allowances,
                                                 List<Path> hidden) {
        if (lock.locked().isEmpty() && lock.pinned().isEmpty()) return lock;
        var root = writeRoot.real();
        var shut = hidden.stream().anyMatch(root::startsWith) && SandboxHiddenRoots.beneath(root, hidden) == null;
        var hiddenInside = hidden.stream().filter(h -> h.startsWith(root)).toList();
        var readOnly = allowances.opened(writeRoot, hidden).stream().map(Allowance::real).toList();
        // judgeAgentFolder opens no folder that holds or lies in a hidden one.
        var changeable = allowances.folders().stream().filter(AgentFolders.Folder::change).map(AgentFolders.Folder::path)
                .toList();
        return lock.keeping(p -> changeable.stream().anyMatch(p::startsWith) || !shut && p.startsWith(root)
                        && hiddenInside.stream().noneMatch(h -> p.startsWith(h) || h.startsWith(p))
                        && readOnly.stream().noneMatch(p::startsWith),
                p -> (!p.equals(root) && !changeable.contains(p) || lock.seals(p))
                        && (changeable.stream().anyMatch(p::startsWith) || !shut && p.startsWith(root)
                                && hiddenInside.stream().noneMatch(p::startsWith)
                                && readOnly.stream().noneMatch(p::startsWith)));
    }

    /** The mount that makes {@code locked} read-only on Linux ({@link LockedPath}): none for a link or an absent path. */
    private static List<String> lockedMount(LockedPath locked) {
        var p = locked.path().toString();
        return switch (locked.shape()) {
            case PRESENT -> List.of("--ro-bind", p, p);
            case LINK, ABSENT -> List.of();
            case MISSING_FILE -> List.of("--ro-bind", "/dev/null", p);
            case MISSING_FOLDER -> List.of("--tmpfs", p, "--remount-ro", p);
        };
    }

    /**
     * Hides again each {@link #DENY_READ_HOME} secret that lies inside an allowed folder, which a bind after the
     * {@code $HOME} tmpfs brought back (JF-387); last, as the macOS profile denies them last. A secret that does not
     * exist adds nothing: bwrap could not create its mount point inside a read-only bind, and would start nothing.
     */
    private static List<String> homeSecretMasks(List<Allowance> opened, String home) {
        var homePath = SandboxHiddenRoots.lexical(home);
        if (homePath == null) return List.of();
        var out = new ArrayList<String>();
        for (var secret : DENY_READ_HOME) {
            var path = SandboxHiddenRoots.canonical(homePath.resolve(secret));
            if (opened.stream().noneMatch(a -> strictlyBelow(path, a.real()))) continue;
            if (Files.isDirectory(path)) out.addAll(List.of("--tmpfs", path.toString()));
            else if (Files.exists(path)) out.addAll(List.of("--ro-bind", "/dev/null", path.toString()));
        }
        return out;
    }

    /**
     * The mounts that give a confined run, and the Main Agent's fence as root, runtime folders of their own,
     * public so a test can pin them on any host: an empty tmpfs over each of {@code runtimeDirs}, where the services
     * outside the sandbox keep their control sockets, then read-only what its commands still need from under them.
     * That is the file {@code /etc/resolv.conf} points at ({@code resolvConf}: systemd-resolved and NetworkManager
     * keep it there, and without it no name resolves) and each {@code pathEnv} folder (NixOS keeps its programs
     * there). A file is bound, never its folder, so no socket beside it comes back.
     */
    public static List<String> linuxOwnRuntime(List<String> runtimeDirs, @Nullable String resolvConf,
                                               @Nullable String pathEnv) {
        var out = new ArrayList<String>();
        var dirs = new ArrayList<Path>();
        for (var dir : runtimeDirs) {
            var path = SandboxHiddenRoots.lexical(dir);
            if (path == null) continue;
            out.addAll(List.of("--tmpfs", dir));
            dirs.add(path);
        }
        var needed = new ArrayList<String>();
        if (resolvConf != null) needed.add(resolvConf);
        if (pathEnv != null) needed.addAll(List.of(pathEnv.split(File.pathSeparator)));
        var kept = new LinkedHashSet<String>();
        for (var entry : needed) {
            var p = SandboxHiddenRoots.lexical(entry);
            if (entry.isEmpty() || p == null || !p.isAbsolute()) continue;
            if (dirs.stream().anyMatch(dir -> strictlyBelow(p, dir))) kept.add(p.toString());
        }
        out.addAll(kept.stream().flatMap(path -> Stream.of("--ro-bind-try", path, path)).toList());
        return List.copyOf(out);
    }

    /** {@link #linuxOwnRuntime} for this host, with the resolver file and the folders of {@code pathEnv} bound back. */
    private static List<String> linuxOwnRuntimeHere(@Nullable String pathEnv) {
        var resolvConf = realPath(RESOLV_CONF);
        return linuxOwnRuntime(linuxRuntimeDirs(), resolvConf == null ? null : resolvConf.toString(), pathEnv);
    }

    /** {@link #LINUX_RUNTIME_DIRS} as this host has them: each real directory once, {@code /var/run} being {@code /run} on most. */
    private static List<String> linuxRuntimeDirs() {
        var out = new LinkedHashSet<String>();
        for (var dir : LINUX_RUNTIME_DIRS) {
            var real = realPath(dir);
            if (real != null && Files.isDirectory(real)) out.add(real.toString());
        }
        return List.copyOf(out);
    }

    /**
     * {@code bwrapArgv} asking for a user namespace of its own, once, whoever runs it. A setuid bwrap makes
     * none unless asked, and without one the sandbox reaches {@code /proc/<pid>/cwd} and
     * {@code /proc/<pid>/root} of the user's other processes: where a JVM looks for its attach trigger file
     * and binds its attach socket, which the sandbox's read-only root and own {@code /tmp} otherwise hide.
     */
    public static List<String> inOwnUserNamespace(List<String> bwrapArgv) {
        if (bwrapArgv.get(1).equals(UNSHARE_USER)) return bwrapArgv;
        var out = new ArrayList<>(bwrapArgv);
        out.add(1, UNSHARE_USER);
        return List.copyOf(out);
    }

    /**
     * One allowance, or the run's write root: {@code written}, absolute, its path as its caller gave it; {@code real},
     * where that led when it was resolved; {@code linked}, whether a link in the path that names it, not in the home
     * folder's own path, makes the two differ; and {@code followed}, false where a link in it could not be followed, so
     * {@code real} is only the path as written.
     */
    private record Allowance(String written, Path real, boolean linked, boolean followed) {

        static Allowance of(String allowance, String home) {
            var written = absHome(home, allowance);
            return of(written, SandboxHiddenRoots.lexical(written), home);
        }

        static Allowance writeRoot(File dir) {
            return writeRoot(dir, dir.toPath(), "");
        }

        /** {@code named} is the folder's path before any link was followed, which {@code dir} may no longer show. */
        static Allowance writeRoot(File dir, Path named, String home) {
            return of(dir.getAbsolutePath(), named.toAbsolutePath().normalize(), home);
        }

        private static Allowance of(String written, @Nullable Path path, String home) {
            var followed = SandboxHiddenRoots.resolved(written);
            var real = followed != null ? followed : SandboxHiddenRoots.canonical(written);
            var homePath = SandboxHiddenRoots.lexical(home);
            var unlinked = path != null && homePath != null && path.startsWith(homePath)
                    ? SandboxHiddenRoots.canonical(home).resolve(homePath.relativize(path)) : path;
            var linked = unlinked == null || !real.equals(unlinked) && !real.equals(SandboxHiddenRoots.spelled(unlinked));
            return new Allowance(written, real, linked, followed != null);
        }
    }

    /**
     * A run's allowances, each resolved once, when its launch starts (JF-1515): the path a check judges is the one the
     * binds, the macOS rules, the program lock and the secret masks take, so none of them resolves it again.
     */
    private record Allowances(List<Allowance> all, String home, List<AgentFolders.Folder> folders) {

        static Allowances of(List<String> allowances, String home) {
            return new Allowances(allowances.stream().map(a -> Allowance.of(a, home)).toList(), home, List.of());
        }

        /** With the folders the operator opened to a custom agent, which {@link #judgeAgentFolder} has just judged. */
        Allowances withFolders(List<AgentFolders.Folder> opened) {
            return new Allowances(all, home, AgentFolders.outerFirst(opened));
        }

        Allowances with(List<Path> more) {
            return new Allowances(Stream.concat(all.stream(), more.stream().map(p -> Allowance.of(p.toString(), home)))
                    .toList(), home, folders);
        }

        /**
         * With each built-in skill that is a folder in the workspace {@code root}, also behind a link of the agent's own. One
         * that leads out of the workspace is left out: bwrap would bind what the sandbox hides, or a folder that holds it.
         */
        Allowances withBuiltInSkills(Path root) {
            var there = builtInSkillFolders(root).stream().map(folder -> Allowance.of(folder, home))
                    .filter(a -> !a.real().equals(root) && a.real().startsWith(root)
                            && Files.isDirectory(a.real(), LinkOption.NOFOLLOW_LINKS));
            return new Allowances(Stream.concat(all.stream(), there).toList(), home, folders);
        }

        /**
         * JF-324: the secrets proxy's trust files sit in the temp folder, which a Linux sandbox replaces with an empty
         * one and a macOS sandbox may write. So each sandbox takes their folder read-only: these with it added, which
         * Linux binds read-only after its temp folder.
         */
        Allowances withTrustFolder() {
            var trust = SecretProxy.trustFolder();
            return trust == null ? this : with(List.of(SandboxHiddenRoots.canonical(trust)));
        }

        /** Those a run confined to {@code writeRoot} is given: all but one {@link #hiddenFolderLinkedTo} finds a folder for. */
        List<Allowance> opened(Allowance writeRoot, List<Path> hidden) {
            var own = SandboxHiddenRoots.beneath(writeRoot.real(), hidden);
            return all.stream().filter(a -> hiddenFolderLinkedTo(a, own, hidden) == null).toList();
        }

        /**
         * The folder of {@code hidden}, or the {@link #DENY_READ_HOME} secret, that {@code allowance} leads to or into
         * through a link, or null. One that is where it is written stays open below such a folder too, as the state in a
         * home folder that itself lies below a hidden one does, and so does one that leads into {@code own}, the run's
         * write root when that is reopened below a hidden folder: the run sees it anyway.
         */
        private @Nullable Path hiddenFolderLinkedTo(Allowance allowance, @Nullable Path own, List<Path> hidden) {
            if (!allowance.linked()) return null;
            var real = allowance.real();
            var closed = own != null && real.startsWith(own) ? Stream.<Path>empty() : hidden.stream();
            var secrets = DENY_READ_HOME.stream().map(s -> SandboxHiddenRoots.canonical(absHome(home, s)));
            return Stream.concat(closed, secrets).filter(folder -> isIn(real, folder)).findFirst().orElse(null);
        }

        /**
         * Why a coding run in {@code writeRoot} is refused, or null: a link in {@code named} leads it into a hidden folder,
         * to where it could change JClaw's own program, or to where nothing can tell.
         */
        @Nullable String linkedFolderRejection(Allowance writeRoot, Path named, List<Path> hidden) {
            if (!writeRoot.followed()) {
                return ("sandbox: %s, the folder the coding run would work in, leads through a link that cannot be followed,"
                        + " so where the run would write is not known. Replace the link with a real folder, and start the run"
                        + " again").formatted(named);
            }
            var folder = hiddenFolderLinkedTo(writeRoot, null, hidden);
            if (folder != null) {
                return ("sandbox: %s, the folder the coding run would work in, leads through a link into"
                        + " %s, which a confined run may not read. Replace the link with a real folder, and start the run again")
                        .formatted(named, folder);
            }
            var program = programFolderLinkedTo(writeRoot);
            return program == null ? null : ("sandbox: %s, the folder the coding run would work in, leads through a link to"
                    + " %s, where the run could change JClaw's own program in %s. Replace the link with a real folder, and"
                    + " start the run again").formatted(named, writeRoot.real(), program);
        }

        /**
         * The folder of JClaw's program, or of the Java it runs on, that {@code writeRoot} leads into, or to a folder that
         * holds it, through a link, or null. An agent's workspace is no part of the program.
         */
        private static @Nullable Path programFolderLinkedTo(Allowance writeRoot) {
            if (!writeRoot.linked()) return null;
            var real = writeRoot.real();
            var workspaces = SandboxHiddenRoots.canonical(WorkspaceFiles.workspaceRoot());
            var java = JavaRuntimeService.runtimeFolders().stream().map(SandboxHiddenRoots::canonical);
            return Stream.concat(OwnFolders.program().stream(), java)
                    .filter(program -> isIn(program, real) || isInProgram(real, program, workspaces))
                    .findFirst().orElse(null);
        }

        /**
         * Why a coding run whose harness declares these as its state is refused, or null when it is not: one of them
         * leads through a link into a folder the run may not read, where the harness would start without its sign-in or
         * settings and not say why.
         */
        @Nullable String linkedStateRejection(Allowance writeRoot, List<Path> hidden) {
            var own = SandboxHiddenRoots.beneath(writeRoot.real(), hidden);
            for (var a : all) {
                var folder = hiddenFolderLinkedTo(a, own, hidden);
                if (folder == null) continue;
                return ("sandbox: %s, where the coding harness keeps its state, leads through a link into %s, which a"
                        + " confined run may not read. Make it a real file or folder, and start the run again")
                        .formatted(a.written(), folder);
            }
            return null;
        }

        /**
         * The hidden folder a link at {@code named}, an agent's workspace, leads {@code workspace} into, or null. A link
         * to a folder beside the workspace enters none: a hidden folder that holds both held the workspace as written.
         */
        private @Nullable Path hiddenFolderEntered(Allowance workspace, Path named, List<Path> hidden) {
            var holder = named.getParent();
            var closed = holder == null || !strictlyBelow(workspace.real(), holder) ? hidden
                    : hidden.stream().filter(h -> !holder.startsWith(h)).toList();
            return hiddenFolderLinkedTo(workspace, null, closed);
        }

        /**
         * The folder of {@code hidden}, or the {@link #DENY_READ_HOME} secret, that lies in {@code workspace}, or null: a
         * shell may write the folder it opens, so one that holds a hidden folder is no workspace for it.
         */
        private @Nullable Path hiddenFolderHeld(Allowance workspace, List<Path> hidden) {
            var secrets = DENY_READ_HOME.stream().map(s -> SandboxHiddenRoots.canonical(absHome(home, s)));
            return Stream.concat(hidden.stream(), secrets).filter(h -> h.startsWith(workspace.real())).findFirst()
                    .orElse(null);
        }
    }

    /** Binds {@code real}, a canonical path, onto itself, among {@code reopened} when it lies below a hidden folder. */
    private static void addBind(List<String> out, List<String> reopened, String flag, Path real, List<Path> hidden) {
        var after = SandboxHiddenRoots.beneath(real, hidden) != null;
        (after ? reopened : out).addAll(List.of(flag, real.toString(), real.toString()));
    }

    private static String writeAllow(String path) {
        return rule("allow", "file-write*", path);
    }

    private static String rule(String action, String operations, String path) {
        return "(" + action + " " + operations + " " + subpath(path) + ")\n";
    }

    private static String subpath(String path) {
        return "(subpath \"" + escapeSeatbelt(path) + "\")";
    }

    /**
     * JCLAW-731: escape a path for safe embedding in a Seatbelt (SBPL /
     * TinyScheme) double-quoted string literal. Backslash and double-quote are
     * the only characters that can terminate or break out of a quoted string;
     * escaping them keeps a hostile session path (e.g. one containing
     * {@code "} and {@code )}) inside the literal, so it can never close the
     * intended {@code (subpath "...")} early and inject a wider grant. Parens
     * need no escaping — they are ordinary characters inside a quoted string.
     * Control characters can't appear in a valid one-line profile and signal a
     * malformed/hostile path, so they are rejected outright (fail closed).
     */
    private static String escapeSeatbelt(String path) {
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) < 0x20) {
                throw new SandboxUnavailableException(
                        "sandbox: refusing to build a profile for a path with control characters: "
                                + path);
            }
        }
        return path.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** Resolve a possibly-$HOME-relative allowance path to absolute. */
    private static String absHome(String home, String path) {
        if (path.startsWith("/")) return path;
        return home.endsWith("/") ? home + path : home + "/" + path;
    }

    /** Thrown when the sandbox is enabled but cannot be applied — fail closed. */
    public static class SandboxUnavailableException extends RuntimeException {
        public SandboxUnavailableException(String message) {
            super(message);
        }
    }

    /**
     * The refusal where a folder of a loosened MCP server's cannot be protected ({@link ProgramLock}): the sandbox works,
     * and the message names the folder and what to change, so a caller adds no advice of its own about the sandbox.
     */
    public static final class ProgramLockException extends SandboxUnavailableException {
        public ProgramLockException(String message) {
            super(message);
        }
    }

    /**
     * The refusal where a folder of JClaw's own could not be covered, since JClaw cannot look at it or make it: the sandbox
     * works, and the message names the folder and what to change, so a caller adds no advice of its own about the sandbox.
     */
    public static final class OwnFolderException extends SandboxUnavailableException {
        public OwnFolderException(String message) {
            super(message);
        }
    }

    /**
     * The refusal where a link leads an agent's workspace to a folder hidden from its shell or to another agent's
     * workspace, or to one that holds either: the sandbox works, and the message names the link, where it leads and what
     * to change, so a caller adds no advice of its own about the sandbox.
     */
    public static final class LinkedWorkspaceException extends SandboxUnavailableException {
        private LinkedWorkspaceException(String where) {
            super(where + REPLACE_THE_LINK);
        }
    }

    /**
     * The refusal where a link took the place of an agent's workspace while its command started: the sandbox works, and
     * the next command's workspace is resolved and judged anew, so a caller says to send the command again.
     */
    public static final class WorkspaceReplacedException extends SandboxUnavailableException {
        private WorkspaceReplacedException(File workspace) {
            super(workspace + ", the agent's workspace, was replaced with a link while the command started");
        }
    }

    /**
     * The fence's refusal while a running process does not answer its scan ({@link SessionCookieScan}): the sandbox
     * works, and the same start goes ahead once that process answers, so a caller says so rather than that this host
     * cannot start one.
     */
    public static final class FenceHeldUpException extends SandboxUnavailableException {
        public FenceHeldUpException(String message) {
            super(message);
        }
    }
}
