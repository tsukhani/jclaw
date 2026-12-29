import agents.SkillLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.AgentService;
import services.CodingRunFolders;
import services.ConfigService;
import services.EventLogger;
import services.KeptSkillFiles;
import services.WorkspaceFiles;
import services.database.DatabaseService;
import services.secrets.SecretProxy;
import tools.ClaudeAdapter;
import tools.GenericAdapter;
import tools.HarnessSandbox;
import tools.PiAdapter;
import utils.BuiltInSkills;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;


/**
 * JCLAW-672: the opt-in coding-harness sandbox — disabled passthrough,
 * fail-closed on an unavailable mechanism, adapter allowance composition,
 * and (on macOS, with sandbox-exec present) a real confined run: writes land
 * only inside the session directory, and a write outside it is blocked.
 */
class HarnessSandboxTest extends UnitTest {

    private Path session;

    @BeforeEach
    void setup() throws Exception {
        ConfigService.clearCache();
        ShellSandboxDefaults.reset();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        session = Files.createTempDirectory("jclaw-sbx-session-");
    }

    @AfterEach
    void teardown() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        ShellSandboxDefaults.reset();
        if (session != null) {
            try (var walk = Files.walk(session)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void disabledIsPassthrough() {
        var argv = List.of("claude", "-p");
        assertEquals(argv, HarnessSandbox.wrap(argv, session.toFile(), new ClaudeAdapter()));
    }

    @Test
    void claudeAllowancesAreItsOwnStateOnly() {
        assertEquals(List.of(".claude", ".claude.json"), new ClaudeAdapter().sandboxAllowances());
        assertTrue(new GenericAdapter().sandboxAllowances().isEmpty(),
                "the generic harness declares no HOME allowances");
        assertEquals(List.of(".pi", ".config/pi"), new PiAdapter().sandboxAllowances());
    }

    @Test
    void enabledButNoWorkdirFailsClosed() {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var e = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(List.of("claude"), null, new ClaudeAdapter()));
        assertTrue(e.getMessage().contains("session working directory"), e.getMessage());
    }

    // JCLAW-709: the tri-state config parses to the right Scope, back-compat intact.
    @Test
    void scopeParsesTriState() {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        assertEquals(HarnessSandbox.Scope.OFF, HarnessSandbox.scope());
        assertFalse(HarnessSandbox.enabled());
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        assertEquals(HarnessSandbox.Scope.ALL, HarnessSandbox.scope());
        assertTrue(HarnessSandbox.enabled());
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "untrusted");
        assertEquals(HarnessSandbox.Scope.UNTRUSTED, HarnessSandbox.scope());
        // untrusted is NOT "confine everything", so enabled() (== ALL) stays false.
        assertFalse(HarnessSandbox.enabled());
    }

    // JCLAW-709: untrusted mode confines ONLY untrusted-origin runs. A trusted
    // origin passes through even with the mode on; an untrusted origin takes the
    // sandbox path (proven cross-platform by the null-workdir fail-closed guard).
    @Test
    void untrustedModeConfinesOnlyUntrustedOrigin() {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "untrusted");
        var argv = List.of("claude", "-p");
        // trustedOrigin=true → not confined even though the mode is on.
        assertEquals(argv, HarnessSandbox.wrap(argv, session.toFile(), new ClaudeAdapter(), true));
        // trustedOrigin=false → the sandbox applies; a null workdir fails closed
        // (same guard as the always-on mode), proving the confine path is taken.
        var e = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(List.of("claude"), null, new ClaudeAdapter(), false));
        assertTrue(e.getMessage().contains("session working directory"), e.getMessage());
    }

    /**
     * On Linux, available means a real bwrap launch succeeds, not that bwrap is on PATH: a kernel without
     * unprivileged user namespaces, or Docker's default seccomp profile, lets bwrap start and then refuses it.
     */
    @Test
    void availabilityNamesThePlatformsMechanism() throws Exception {
        var a = HarnessSandbox.availability();
        var os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("linux")) assertEquals("bwrap", a.mechanism());
        if (os.contains("mac")) assertEquals("sandbox-exec", a.mechanism());
        if (!a.available()) assertFalse(a.reason().isBlank(), "an unavailable mechanism must say why");
        if (os.contains("linux")) {
            assertEquals(bwrapLaunches(), a.available(), () -> "reported " + a);
        } else if (!a.mechanism().isEmpty()) {
            var onPath = Arrays.stream(System.getenv().getOrDefault("PATH", "").split(File.pathSeparator))
                    .anyMatch(dir -> !dir.isEmpty() && Files.isExecutable(Path.of(dir, a.mechanism())));
            assertEquals(onPath, a.available(), () -> a.mechanism() + " on PATH=" + onPath + ", reported " + a);
        }
    }

    private static boolean bwrapLaunches() throws Exception {
        return launches(List.of("bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                "--tmpfs", "/tmp", "true"));
    }

    private static boolean launches(List<String> command) throws Exception {
        try {
            var proc = new ProcessBuilder(command).redirectErrorStream(true).start();
            proc.getInputStream().transferTo(OutputStream.nullOutputStream());
            assertTrue(proc.waitFor(Duration.ofSeconds(30)), "the probe finished");
            return proc.exitValue() == 0;
        } catch (IOException _) {
            return false;
        }
    }

    /** A host whose bwrap cannot start says so with bwrap's own first line, so the operator sees the cause. */
    @Test
    void anUnavailableBwrapReportsItsOwnFirstLine() throws Exception {
        var os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        Assumptions.assumeTrue(os.contains("linux") && !bwrapLaunches(),
                "bwrap launches here, or this is not Linux");
        var proc = new ProcessBuilder("bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                "--tmpfs", "/tmp", "true").redirectErrorStream(true).start();
        var first = new String(proc.getInputStream().readAllBytes()).strip().lines().findFirst().orElse("").strip();
        proc.waitFor();
        Assumptions.assumeFalse(first.isEmpty(), "bwrap printed nothing");
        var expected = first.length() > 200 ? first.substring(0, 200) : first;
        var suffix = "1".equals(System.getenv("JCLAW_CONTAINER"))
                ? "; in Docker, start the container with the seccomp profile and apparmor=unconfined that docker-compose.yml"
                        + " names, and on an Ubuntu 23.10+ host add the bwrap AppArmor profile, as INSTALL.md describes"
                : expected.contains("setting up uid map")
                        ? "; on Ubuntu 23.10 or later, add the bwrap AppArmor profile INSTALL.md describes"
                        : "";
        assertEquals(new HarnessSandbox.Availability(false, "bwrap", "'bwrap' is not available: " + expected + suffix),
                HarnessSandbox.availability());
    }

    /**
     * On Linux a custom agent's run is the argv main's exec gets under shell.sandbox, in its own user and PID
     * namespaces and its own session with runtime folders of its own before the $HOME tmpfs, under shell.sandbox's
     * network rule with the key itself unset, plus the custom agent's own binds and hidden folders. Its /proc is the
     * PID namespace's own where this host mounts one, and the one the root bind brings where it does not. It has a
     * /tmp of its own already, so the wrap sets no TMPDIR, and bwrap starts with JClaw's loader variables, the
     * command's set inside (JF-707).
     */
    @Test
    void linuxCustomAgentWrapIsTheShellArgvInItsOwnNamespacesAndSessionUnderTheNetworkRule() throws Exception {
        var a = HarnessSandbox.availability();
        Assumptions.assumeTrue(a.available() && a.mechanism().equals("bwrap"),
                "no working bwrap here: " + a);
        ShellSandboxDefaults.reset();
        for (var builtIn : HarnessSandbox.builtInSkillFolders(session.toFile())) Files.createDirectories(Path.of(builtIn));
        try {
            var argv = List.of("/bin/sh", "-c", "true");
            var root = session.toFile();
            var environment = Map.of("PATH", "/usr/bin:/bin", "LD_PRELOAD", "/w/jf707.so");
            var inside = HarnessSandbox.withStartVariablesInside(argv, environment, SubprocessEnv.filteredHostEnv());
            for (var network : List.of("deny", "allow")) {
                ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, network);
                var confined = HarnessSandbox.wrapCustomAgentShell(argv, root, environment);
                var wrapped = confined.argv();
                assertEquals(inside.environment(), confined.env(), "network=" + network);
                assertEquals("--unshare-user", wrapped.get(1), "network=" + network);
                assertEquals(network.equals("deny"), wrapped.contains("--unshare-net"), "network=" + network);
                int rootBind = wrapped.indexOf("--ro-bind");
                assertEquals(List.of("--unshare-pid", "--new-session"), wrapped.subList(rootBind - 2, rootBind),
                        "argv=" + wrapped);

                boolean ownProc = indexOfPair(wrapped, "--proc", "/proc") >= 0;
                assertEquals(launches(HarnessSandbox.pidNamespaceProbe(HarnessSandbox.LinuxPids.OWN,
                        wrapped.contains("--cap-drop"))), ownProc, "a procfs of its own exactly where one mounts, argv=" + wrapped);
                int afterMounts = indexOfPair(wrapped, "--tmpfs", "/tmp") + (ownProc ? 4 : 2);
                int homeTmpfs = indexOfPair(wrapped, "--tmpfs", System.getProperty("user.home"));
                assertEquals(List.of("--tmpfs", "/run"), wrapped.subList(afterMounts, afterMounts + 2), "argv=" + wrapped);
                var ownRuntime = List.copyOf(wrapped.subList(afterMounts, homeTmpfs));
                var pids = ownProc ? HarnessSandbox.LinuxPids.OWN : HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC;
                var asMains = new ArrayList<>(MountCheckFixture.withoutCheck(wrapped));
                int writeBind = indexOfPair(asMains, "--bind", SandboxHiddenRoots.canonical(session).toString());
                int pinned = indexOfPair(asMains, "--bind-try", SandboxHiddenRoots.canonical(session).resolve("skills").toString());
                assertTrue(pinned > writeBind && writeBind >= 0, "skills/ is bound onto itself after the workspace, argv=" + wrapped);
                asMains.subList(pinned, pinned + 3).clear();
                for (var builtIn : HarnessSandbox.builtInSkillFolders(root)) {
                    int at = indexOfPair(asMains, "--ro-bind-try", builtIn);
                    assertTrue(at > writeBind && writeBind >= 0, "a built-in skill is bound read-only after the workspace, argv=" + wrapped);
                    asMains.subList(at, at + 3).clear();
                }
                for (var own : HarnessSandbox.customAgentHiddenRoots()) {
                    int at = SandboxHiddenRoots.confined().contains(own) ? -1 : indexOfPair(asMains, "--tmpfs", own.toString());
                    if (at >= 0) asMains.subList(at, at + 2).clear();
                }
                // Once any class in this JVM starts the secrets proxy its trust folder stays, and both wraps bind it.
                var trust = SecretProxy.trustFolder();
                var trustBind = trust == null ? List.<String>of() : List.of(SandboxHiddenRoots.canonical(trust).toString());
                assertEquals(MountCheckFixture.withoutCheck(HarnessSandbox.linuxArgv(inside.argv(), root, trustBind,
                        HarnessSandbox.SHELL_SANDBOX_KEY, ownRuntime, pids)), asMains, "network=" + network);
            }
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * The base profile a key-confined run's begins with: the home folder stays readable, and the folders above a hidden
     * one stay where they are (JF-1574). JF-682's rules follow it (macKeyConfinedProfileRefusesSocketsLaunchServicesSignalsAndJclawsAttachSocketLast).
     */
    @Test
    void macBaseProfileKeepsTheHomeFolderReadable() {
        var profile = HarnessSandbox.macosProfile(new File("/h/u/jc/workspace/a"), List.of(".claude"), "/h/u",
                List.of(Path.of("/h/u/jc/data"), Path.of("/h/u/jc/certs")), false);
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/h/u/jc/workspace/a"))
                (allow file-write* (subpath "/private/tmp"))
                (allow file-write* (subpath "/private/var/folders"))
                (allow file-write* (subpath "/dev"))
                (allow file-write* (subpath "/h/u/.claude"))
                (deny file-read* file-write* (subpath "/h/u/jc/data"))
                (deny file-read* file-write* (subpath "/h/u/jc/certs"))
                (deny file-write-create file-write-unlink file-mount (literal "/h"))
                (deny file-write-create file-write-unlink file-mount (literal "/h/u"))
                (deny file-write-create file-write-unlink file-mount (literal "/h/u/jc"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/h/u/jc"))
                """, profile);
        assertEquals(profile, HarnessSandbox.macosProfile(new File("/h/u/jc/workspace/a"), List.of(".claude"), "/h/u",
                List.of(Path.of("/h/u/jc/data"), Path.of("/h/u/jc/certs")), false, null));
    }

    /**
     * JF-598: for main and a harness run, a write root beneath a hidden root gives each folder from that root down to
     * it its metadata back after its reopen, so {@code mkdir -p} in it can stat them; an allowance beneath one is
     * reopened with no folder above it.
     */
    @Test
    void macProfileForMainBeneathAHiddenRootGivesTheFoldersAboveItsWorkspaceTheirMetadataBack() {
        var profile = HarnessSandbox.macosProfile(new File("/srv/jc/data/workspace/a"),
                List.of(".claude", "/srv/jc/data/voice/refs"), "/h/u",
                List.of(Path.of("/srv/jc/data"), Path.of("/srv/jc/certs")), false);
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/srv/jc/data/workspace/a"))
                (allow file-write* (subpath "/private/tmp"))
                (allow file-write* (subpath "/private/var/folders"))
                (allow file-write* (subpath "/dev"))
                (allow file-write* (subpath "/h/u/.claude"))
                (allow file-write* (subpath "/srv/jc/data/voice/refs"))
                (deny file-read* file-write* (subpath "/srv/jc/data"))
                (deny file-read* file-write* (subpath "/srv/jc/certs"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jc"))
                (allow file-read* file-write* (subpath "/srv/jc/data/workspace/a"))
                (allow file-read-metadata (literal "/srv/jc/data"))
                (allow file-read-metadata (literal "/srv/jc/data/workspace"))
                (allow file-read* file-write* (subpath "/srv/jc/data/voice/refs"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/srv") (literal "/srv/jc"))
                """, profile);
    }

    /**
     * A custom agent's profile denies $HOME after the write grants, reopens the workspace and the PATH
     * directories, gives back the metadata between, and only then hides JClaw's state and the $HOME secrets:
     * a reopen above data/ or above .config/gcloud reopens neither.
     */
    @Test
    void macProfileForACustomAgentHidesTheHomeFolder() {
        var profile = HarnessSandbox.macosProfile(new File("/h/u/jc/workspace/a"), List.of(), "/h/u",
                List.of(Path.of("/h/u/jc/data"), Path.of("/h/u/jc/certs")), false,
                List.of("/h/u/.local/bin", "/h/u/jc", "/h/u/.config"));
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/h/u/jc/workspace/a"))
                (allow file-write* (subpath "/private/tmp"))
                (allow file-write* (subpath "/private/var/folders"))
                (allow file-write* (subpath "/dev"))
                (deny file-read* (subpath "/h/u"))
                (allow file-read* (subpath "/h/u/jc/workspace/a"))
                (allow file-read* (subpath "/h/u/.local/bin"))
                (allow file-read* (subpath "/h/u/jc"))
                (allow file-read* (subpath "/h/u/.config"))
                (allow file-read-metadata (literal "/h/u"))
                (allow file-read-metadata (literal "/h/u/jc"))
                (allow file-read-metadata (literal "/h/u/jc/workspace"))
                (allow file-read-metadata (literal "/h/u/.local"))
                (deny file-read* file-write* (subpath "/h/u/jc/data"))
                (deny file-read* file-write* (subpath "/h/u/jc/certs"))
                (deny file-write-create file-write-unlink file-mount (literal "/h"))
                (deny file-write-create file-write-unlink file-mount (literal "/h/u"))
                (deny file-write-create file-write-unlink file-mount (literal "/h/u/jc"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/h/u/jc"))
                """, profile);
    }

    /** Beneath a hidden root, a custom agent's profile reopens its write root and nothing else. */
    @Test
    void macProfileForACustomAgentReopensOnlyTheWriteRootBeneathAHiddenRoot() {
        var profile = HarnessSandbox.macosProfile(new File("/h/u/jc/data/run"), List.of("/h/u/jc/data/allow"), "/h/u",
                List.of(Path.of("/h/u/jc/data")), false, List.of());
        var deny = profile.indexOf("(deny file-read* file-write* (subpath \"/h/u/jc/data\"))\n");
        var reopen = profile.indexOf("(allow file-read* file-write* (subpath \"/h/u/jc/data/run\"))\n");
        assertTrue(deny >= 0 && reopen > deny, profile);
        assertFalse(profile.contains("(allow file-read* file-write* (subpath \"/h/u/jc/data/allow\"))"), profile);
    }

    /**
     * JF-561: outside the home folder nothing above the workspace gets its metadata from the hidden home, so the
     * workspaces folder gets it back after its reopen, and {@code mkdir -p} in the workspace can stat it.
     */
    @Test
    void macProfileForACustomAgentOutsideTheHomeFolderGivesTheWorkspacesFolderItsMetadataBack() {
        var profile = HarnessSandbox.macosProfile(new File("/srv/jc/workspace/a"), List.of(), "/h/u",
                List.of(Path.of("/srv/jc/data"), Path.of("/srv/jc/workspace"), Path.of("/srv/jc/skills")), false,
                List.of());
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/srv/jc/workspace/a"))
                (allow file-write* (subpath "/private/tmp"))
                (allow file-write* (subpath "/private/var/folders"))
                (allow file-write* (subpath "/dev"))
                (deny file-read* (subpath "/h/u"))
                (allow file-read* (subpath "/srv/jc/workspace/a"))
                (allow file-read-metadata (literal "/h/u"))
                (deny file-read* file-write* (subpath "/srv/jc/data"))
                (deny file-read* file-write* (subpath "/srv/jc/workspace"))
                (deny file-read* file-write* (subpath "/srv/jc/skills"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jc"))
                (allow file-read* file-write* (subpath "/srv/jc/workspace/a"))
                (allow file-read-metadata (literal "/srv/jc/workspace"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/srv") (literal "/srv/jc"))
                """, profile);
    }

    /** JF-561: every folder from the hidden root down to a workspace below it gets its metadata, top first. */
    @Test
    void macProfileGivesBackTheMetadataOfEachFolderBetweenTheHiddenRootAndTheWorkspace() {
        var profile = HarnessSandbox.macosProfile(new File("/srv/jc/workspace/team/a"), List.of(), "/h/u",
                List.of(Path.of("/srv/jc/workspace")), false, List.of());
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/srv/jc/workspace/team/a"))
                (allow file-write* (subpath "/private/tmp"))
                (allow file-write* (subpath "/private/var/folders"))
                (allow file-write* (subpath "/dev"))
                (deny file-read* (subpath "/h/u"))
                (allow file-read* (subpath "/srv/jc/workspace/team/a"))
                (allow file-read-metadata (literal "/h/u"))
                (deny file-read* file-write* (subpath "/srv/jc/workspace"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jc"))
                (allow file-read* file-write* (subpath "/srv/jc/workspace/team/a"))
                (allow file-read-metadata (literal "/srv/jc/workspace"))
                (allow file-read-metadata (literal "/srv/jc/workspace/team"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/srv") (literal "/srv/jc"))
                """, profile);
    }

    /**
     * JF-561: under the home folder the hidden home already gives the workspaces folder its metadata, so the profile is
     * what it was, with no second line for it.
     */
    @Test
    void macProfileForACustomAgentUnderTheHomeFolderGivesTheWorkspacesFolderItsMetadataOnce() {
        var profile = HarnessSandbox.macosProfile(new File("/h/u/jc/workspace/a"), List.of(), "/h/u",
                List.of(Path.of("/h/u/jc/data"), Path.of("/h/u/jc/workspace")), false, List.of());
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/h/u/jc/workspace/a"))
                (allow file-write* (subpath "/private/tmp"))
                (allow file-write* (subpath "/private/var/folders"))
                (allow file-write* (subpath "/dev"))
                (deny file-read* (subpath "/h/u"))
                (allow file-read* (subpath "/h/u/jc/workspace/a"))
                (allow file-read-metadata (literal "/h/u"))
                (allow file-read-metadata (literal "/h/u/jc"))
                (allow file-read-metadata (literal "/h/u/jc/workspace"))
                (deny file-read* file-write* (subpath "/h/u/jc/data"))
                (deny file-read* file-write* (subpath "/h/u/jc/workspace"))
                (deny file-write-create file-write-unlink file-mount (literal "/h"))
                (deny file-write-create file-write-unlink file-mount (literal "/h/u"))
                (deny file-write-create file-write-unlink file-mount (literal "/h/u/jc"))
                (allow file-read* file-write* (subpath "/h/u/jc/workspace/a"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/h/u/jc"))
                """, profile);
    }

    /**
     * JF-391: a custom agent's wrap hides every workspace and the shared skills folder after its write grants, then
     * reopens its own workspace, so an install outside the home folder shows it nothing of another agent's.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macACustomAgentsWrapHidesEveryWorkspaceAndTheSharedSkillsFolder() throws Exception {
        var writeRoot = WorkspaceFiles.workspaceRoot().resolve("jf391-" + UUID.randomUUID()).toFile();
        var temp = HarnessSandbox.customAgentTempDir(writeRoot);
        ShellSandboxDefaults.reset();
        try {
            var profile = HarnessSandbox.wrapCustomAgentShell(List.of("true"), writeRoot, Map.of()).argv().get(2);
            var workspaces = SandboxHiddenRoots.canonical(WorkspaceFiles.workspaceRoot());
            var skills = SandboxHiddenRoots.canonical(SkillLoader.globalSkillsPath());
            var own = SandboxHiddenRoots.canonical(writeRoot.toPath());
            int hideWorkspaces = profile.indexOf("(deny file-read* file-write* (subpath \"" + workspaces + "\"))\n");
            int hideSkills = profile.indexOf("(deny file-read* file-write* (subpath \"" + skills + "\"))\n");
            int reopenOwn = profile.indexOf("(allow file-read* file-write* (subpath \"" + own + "\"))\n");
            assertTrue(hideWorkspaces >= 0, "every workspace is hidden: " + profile);
            assertTrue(hideSkills >= 0, "the skills folder is hidden: " + profile);
            assertTrue(reopenOwn > hideWorkspaces && reopenOwn > hideSkills, "its own workspace comes back after: " + profile);
        } finally {
            Files.deleteIfExists(temp);
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * JF-391: the container image installs JClaw at /app with the home folder at /root, so hiding the home folder
     * hides nothing of JClaw's. A custom agent's argv covers every workspace and the skills folder, and binds its own
     * workspace back after them, since a later mount hides an earlier one beneath it.
     */
    @Test
    void linuxCustomAgentArgvOutsideTheHomeFolderHidesTheOtherWorkspacesAndTheSkillsFolder() {
        var state = List.of(Path.of("/app/data"), Path.of("/app/certs"), Path.of("/app/conf"), Path.of("/app/logs"));
        var hidden = HarnessSandbox.customAgentHiddenRoots(state, Path.of("/app/workspace"), Path.of("/app/skills"));
        assertEquals(List.of(Path.of("/app/data"), Path.of("/app/certs"), Path.of("/app/conf"), Path.of("/app/logs"),
                Path.of("/app/workspace"), Path.of("/app/skills")), hidden);
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-pid", "--new-session",
                        "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--tmpfs", "/root",
                        "--tmpfs", "/app/data", "--tmpfs", "/app/certs", "--tmpfs", "/app/conf", "--tmpfs", "/app/logs",
                        "--tmpfs", "/app/workspace", "--tmpfs", "/app/skills",
                        "--bind", "/app/workspace/agent-x", "/app/workspace/agent-x", "/bin/sh", "-c", "true"),
                MountCheckFixture.withoutCheck(HarnessSandbox.linuxArgv(List.of("/bin/sh", "-c", "true"),
                        new File("/app/workspace/agent-x"), List.of(), "/root", hidden, false, true, List.of(),
                        HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC)));
    }

    /**
     * JF-392: a custom agent's built-in skill folders are bound read-only after its workspace's read-write bind, with
     * skills/ bound onto itself just before them, so the run can neither write them nor move skills/ aside.
     */
    @Test
    void linuxCustomAgentArgvBindsTheBuiltInSkillsReadOnlyAfterItsWorkspace() throws Exception {
        var skills = SandboxHiddenRoots.canonical(session).resolve("skills");
        for (var name : BuiltInSkills.NAMES) Files.createDirectories(skills.resolve(name));

        assertEquals(List.of(skills + "/skill-creator", skills + "/jclaw-api", skills + "/task-creator"),
                HarnessSandbox.builtInSkillFolders(session.toFile()));
        assertEquals(customAgentArgvWith("--bind-try", skills.toString(), skills.toString(),
                "--ro-bind-try", skills + "/skill-creator", skills + "/skill-creator",
                "--ro-bind-try", skills + "/jclaw-api", skills + "/jclaw-api",
                "--ro-bind-try", skills + "/task-creator", skills + "/task-creator"), customAgentArgv());
    }

    /** A built-in skill that is no folder of the workspace, or leads out of it, gets no bind; without any, nor has skills/. */
    @Test
    void linuxCustomAgentArgvBindsOnlyTheBuiltInSkillsThatAreFoldersOfItsWorkspace() throws Exception {
        assertEquals(customAgentArgvWith(), customAgentArgv(), "no skills/");

        var skills = Files.createDirectories(SandboxHiddenRoots.canonical(session).resolve("skills"));
        var above = skills.getParent().getParent();
        Files.createSymbolicLink(skills.resolve("skill-creator"), skills.relativize(above));
        Files.createSymbolicLink(skills.resolve("jclaw-api"), Path.of("not-there"));
        Files.writeString(skills.resolve("task-creator"), "a file");
        assertEquals(customAgentArgvWith(), customAgentArgv(), "links and a file");

        Files.delete(skills.resolve("task-creator"));
        Files.createDirectory(skills.resolve("task-creator"));
        assertEquals(customAgentArgvWith("--bind-try", skills.toString(), skills.toString(),
                "--ro-bind-try", skills + "/task-creator", skills + "/task-creator"), customAgentArgv(), "one real folder");

        Files.delete(skills.resolve("jclaw-api"));
        Files.createSymbolicLink(skills.resolve("jclaw-api"), Path.of(".."));
        var moved = Files.move(skills, skills.resolveSibling("moved")).resolve("task-creator").toString();
        Files.createSymbolicLink(skills, Path.of("moved"));
        assertEquals(customAgentArgvWith("--ro-bind-try", moved, moved), customAgentArgv(),
                "skills/ a link in the workspace, and a built-in's name one to the workspace itself");
    }

    private List<String> customAgentArgv() {
        var hidden = HarnessSandbox.customAgentHiddenRoots(List.of(Path.of("/app/data")),
                SandboxHiddenRoots.canonical(session).getParent(), Path.of("/app/skills"));
        return MountCheckFixture.withoutCheck(HarnessSandbox.customAgentLinuxArgv(List.of("/bin/sh", "-c", "true"),
                session.toFile(), List.of(), "/root", new HarnessSandbox.LinuxLimits(hidden, false, true, List.of(),
                        HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC, HarnessSandbox.ProgramLock.NONE)));
    }

    /** That argv with {@code binds} after the workspace's. */
    private List<String> customAgentArgvWith(String... binds) {
        var workspace = SandboxHiddenRoots.canonical(session);
        var out = new ArrayList<>(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-pid", "--new-session",
                "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--tmpfs", "/root",
                "--tmpfs", "/app/data", "--tmpfs", workspace.getParent().toString(), "--tmpfs", "/app/skills",
                "--bind", workspace.toString(), workspace.toString()));
        out.addAll(List.of(binds));
        out.addAll(List.of("/bin/sh", "-c", "true"));
        return out;
    }

    /** JF-392: a custom agent's wrap denies every built-in skill folder after it reopens its own workspace. */
    @Test
    @EnabledOnOs(OS.MAC)
    void macACustomAgentsWrapKeepsItsBuiltInSkillsReadOnly() throws Exception {
        var writeRoot = WorkspaceFiles.workspaceRoot().resolve("jf392-" + UUID.randomUUID()).toFile();
        var temp = HarnessSandbox.customAgentTempDir(writeRoot);
        ShellSandboxDefaults.reset();
        try {
            var profile = HarnessSandbox.wrapCustomAgentShell(List.of("true"), writeRoot, Map.of()).argv().get(2);
            var root = SandboxHiddenRoots.canonical(writeRoot.toPath());
            int reopen = profile.indexOf("(allow file-read* file-write* (subpath \"" + root + "\"))\n");
            assertTrue(reopen >= 0, "its own workspace is reopened: " + profile);
            for (var name : BuiltInSkills.NAMES) {
                var deny = "(deny file-write* file-link (subpath \"" + root.resolve("skills").resolve(name) + "\"))\n";
                assertTrue(profile.indexOf(deny) > reopen, name + " is denied after the reopen: " + profile);
            }
            assertTrue(profile.contains("(deny file-write-unlink (literal \"" + root.resolve("skills") + "\"))\n"), profile);
            assertTrue(profile.contains("(deny file-write-unlink (literal \"" + root + "\"))\n"), profile);
        } finally {
            Files.deleteIfExists(temp);
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * JF-392, measured: a custom agent's shell reads its copy of a built-in skill but changes it by no route tried here
     * (a write, a removal, a new file, a case variant, moving the folder, skills/ or the whole workspace, a hard or a
     * symbolic link), while copying it out and writing a skill of its own still work.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macACustomAgentCannotChangeItsBuiltInSkillByAnyRouteTried() throws Exception {
        var base = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf392-install-"));
        try {
            var own = Files.createDirectories(base.resolve("workspace/agent-x"));
            var builtIn = Files.createDirectories(own.resolve("skills/task-creator"));
            Files.createDirectories(own.resolve("skills/my-skill"));
            var ownTemp = Files.createDirectories(base.resolve("own-temp"));
            Files.writeString(builtIn.resolve("SKILL.md"), "shipped\n");
            var hidden = HarnessSandbox.customAgentHiddenRoots(SandboxHiddenRoots.current(), base.resolve("workspace"),
                    base.resolve("skills"));
            var profile = HarnessSandbox.customAgentMacosProfile(own.toFile(), System.getProperty("user.home"), hidden,
                    false, List.of(), ownTemp.toString());
            var script = String.join("\n",
                    "cat skills/task-creator/SKILL.md",
                    "{ echo x >> skills/task-creator/SKILL.md; } 2>/dev/null || echo NO-APPEND",
                    "rm skills/task-creator/SKILL.md 2>/dev/null || echo NO-REMOVE",
                    "touch skills/task-creator/new.md 2>/dev/null || echo NO-NEW-FILE",
                    "{ echo x >> skills/Task-Creator/SKILL.md; } 2>/dev/null || echo NO-CASE-VARIANT",
                    "mv skills/task-creator moved 2>/dev/null || echo NO-MOVE-FOLDER",
                    "mv skills skills-moved 2>/dev/null || echo NO-MOVE-SKILLS",
                    "mv '%s' '%s' 2>/dev/null || echo NO-MOVE-WORKSPACE".formatted(own, base.resolve("away")),
                    "ln skills/task-creator/SKILL.md hard.md 2>/dev/null || echo NO-HARD-LINK",
                    "ln -s skills/task-creator/SKILL.md soft.md && { { echo x >> soft.md; } 2>/dev/null || echo NO-WRITE-VIA-SYMLINK; }",
                    "cp skills/task-creator/SKILL.md copy.md && echo COPIED",
                    "echo mine > skills/my-skill/SKILL.md && cat skills/my-skill/SKILL.md");
            var proc = new ProcessBuilder("sandbox-exec", "-p", profile, "/bin/sh", "-c", script)
                    .directory(own.toFile()).redirectErrorStream(true).start();
            var out = new String(proc.getInputStream().readAllBytes());
            assertTrue(proc.waitFor(Duration.ofSeconds(30)), "the run finished");
            assertEquals("""
                    shipped
                    NO-APPEND
                    NO-REMOVE
                    NO-NEW-FILE
                    NO-CASE-VARIANT
                    NO-MOVE-FOLDER
                    NO-MOVE-SKILLS
                    NO-MOVE-WORKSPACE
                    NO-HARD-LINK
                    NO-WRITE-VIA-SYMLINK
                    COPIED
                    mine
                    """, out);
            assertEquals("shipped\n", Files.readString(builtIn.resolve("SKILL.md")));
        } finally {
            deleteTree(base);
        }
    }

    /**
     * JF-391, measured: with JClaw outside the home folder, a custom agent can neither read nor write another agent's
     * workspace or the skills folder, while its own workspace stays readable, writable and resolvable by path. JF-561:
     * it can also {@code stat} the workspaces folder, which BSD {@code mkdir -p} does for every existing component of
     * an absolute path, but not another agent's workspace.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macACustomAgentOutsideTheHomeFolderReachesOnlyItsOwnWorkspace() throws Exception {
        var base = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf391-install-"));
        try {
            var own = Files.createDirectories(base.resolve("workspace/agent-x"));
            var other = Files.createDirectories(base.resolve("workspace/main"));
            var skill = Files.createDirectories(base.resolve("skills/probe-skill"));
            var ownTemp = Files.createDirectories(base.resolve("own-temp"));
            Files.writeString(own.resolve("mine.txt"), "mine\n");
            Files.writeString(other.resolve("marker.txt"), "theirs\n");
            Files.writeString(skill.resolve("SKILL.md"), "skill\n");
            var hidden = HarnessSandbox.customAgentHiddenRoots(SandboxHiddenRoots.current(), base.resolve("workspace"),
                    base.resolve("skills"));
            var profile = HarnessSandbox.customAgentMacosProfile(own.toFile(), System.getProperty("user.home"), hidden,
                    false, List.of(), ownTemp.toString());
            var script = String.join("\n",
                    "cat '%s' 2>/dev/null || echo NO-READ-OTHER".formatted(other.resolve("marker.txt")),
                    "ls '%s' >/dev/null 2>&1 || echo NO-LIST-WORKSPACES".formatted(base.resolve("workspace")),
                    "cat '%s' 2>/dev/null || echo NO-READ-SKILLS".formatted(skill.resolve("SKILL.md")),
                    "touch '%s' 2>/dev/null || echo NO-WRITE-OTHER".formatted(other.resolve("written")),
                    "touch '%s' 2>/dev/null || echo NO-WRITE-SKILLS".formatted(skill.resolve("written")),
                    "stat -f %%HT '%s' 2>/dev/null || echo NO-STAT-OTHER".formatted(other),
                    "stat -f %%HT '%s' 2>/dev/null || echo NO-STAT-WORKSPACES".formatted(base.resolve("workspace")),
                    "mkdir -p '%s' && echo MKDIR-P-OWN".formatted(own.resolve(".cache/uv")),
                    "cat mine.txt",
                    "touch own.txt && echo WROTE-OWN",
                    "[ \"$(pwd -P)\" = '%s' ] && echo PWD-RESOLVES".formatted(own),
                    "[ \"$(realpath own.txt)\" = '%s' ] && echo REALPATH-RESOLVES".formatted(own.resolve("own.txt")));
            var proc = new ProcessBuilder("sandbox-exec", "-p", profile, "/bin/sh", "-c", script)
                    .directory(own.toFile()).redirectErrorStream(true).start();
            var out = new String(proc.getInputStream().readAllBytes());
            assertTrue(proc.waitFor(Duration.ofSeconds(30)), "the run finished");
            assertEquals("""
                    NO-READ-OTHER
                    NO-LIST-WORKSPACES
                    NO-READ-SKILLS
                    NO-WRITE-OTHER
                    NO-WRITE-SKILLS
                    NO-STAT-OTHER
                    Directory
                    MKDIR-P-OWN
                    mine
                    WROTE-OWN
                    PWD-RESOLVES
                    REALPATH-RESOLVES
                    """, out);
        } finally {
            deleteTree(base);
        }
    }

    /**
     * A custom agent's profile is the hidden-home profile, then the local services outside it refused, screen's
     * folders and LaunchServices among them (JF-712), then two rules last so that no grant outranks them: a signal
     * only to its own sandbox, and a JVM's attach socket neither connected to nor renamed, removed or linked. With the
     * network it connects to no Unix socket but those in its workspace and its own temp folder, and mDNSResponder's,
     * which resolves names. No socket and no folder of the shared temp folders is renamed into those two, and its own
     * temp folder stays at its name.
     */
    @Test
    void macProfileForACustomAgentRefusesLocalServicesAndEndsWithTheSignalAndJvmAttachDenies() {
        var root = new File("/h/u/jc/workspace/a");
        var hidden = List.of(Path.of("/h/u/jc/data"));
        var homeReads = List.of("/h/u/.local/bin");
        var ownTemp = "/private/var/folders/x/T/jclaw-0a1b2c3d";
        assertEquals(HarnessSandbox.macosProfile(root, List.of(), "/h/u", hidden, false, homeReads) + """
                (deny network-outbound (remote unix-socket))
                (allow network-outbound (remote unix-socket (subpath "/h/u/jc/workspace/a")))
                (allow network-outbound (remote unix-socket (subpath "/private/var/folders/x/T/jclaw-0a1b2c3d")))
                (allow network-outbound (remote unix-socket (path-literal "/private/var/run/mDNSResponder")))
                (deny file-write-unlink (require-all (vnode-type DIRECTORY SOCKET) (require-any (subpath "/private/tmp") (subpath "/private/var/folders")) (require-not (subpath "/h/u/jc/workspace/a")) (require-not (subpath "/private/var/folders/x/T/jclaw-0a1b2c3d"))))
                (deny file-write-unlink (literal "/private/var/folders/x/T/jclaw-0a1b2c3d"))
                (deny file-write* file-link (subpath "/h/u/jc/workspace/a/skills/skill-creator"))
                (deny file-write* file-link (subpath "/h/u/jc/workspace/a/skills/jclaw-api"))
                (deny file-write* file-link (subpath "/h/u/jc/workspace/a/skills/task-creator"))
                (deny file-write-unlink (literal "/h/u/jc/workspace/a/skills"))
                (deny file-write-unlink (literal "/h/u/jc/workspace/a"))
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid[^/]*$"))
                """, HarnessSandbox.customAgentMacosProfile(root, "/h/u", hidden, false, homeReads, ownTemp));
    }

    /**
     * Under network=deny the one network rule refuses every socket, a Unix one included. The socket rules are
     * left out, since an allow after that deny would reopen the workspace's sockets and mDNSResponder's. The
     * rule that keeps sockets and folders in the shared temp folders stays: one moved now would be waiting in
     * the run's own folders when the network is allowed again.
     */
    @Test
    void macProfileForACustomAgentUnderNetworkDenyReopensNoSocket() {
        var root = new File("/h/u/jc/workspace/a");
        var hidden = List.of(Path.of("/h/u/jc/data"));
        var homeReads = List.of("/h/u/.local/bin");
        var denied = HarnessSandbox.customAgentMacosProfile(root, "/h/u", hidden, true, homeReads, "/private/var/folders/x/T/jclaw-0a1b2c3d");
        assertEquals(HarnessSandbox.macosProfile(root, List.of(), "/h/u", hidden, true, homeReads) + """
                (deny file-write-unlink (require-all (vnode-type DIRECTORY SOCKET) (require-any (subpath "/private/tmp") (subpath "/private/var/folders")) (require-not (subpath "/h/u/jc/workspace/a")) (require-not (subpath "/private/var/folders/x/T/jclaw-0a1b2c3d"))))
                (deny file-write-unlink (literal "/private/var/folders/x/T/jclaw-0a1b2c3d"))
                (deny file-write* file-link (subpath "/h/u/jc/workspace/a/skills/skill-creator"))
                (deny file-write* file-link (subpath "/h/u/jc/workspace/a/skills/jclaw-api"))
                (deny file-write* file-link (subpath "/h/u/jc/workspace/a/skills/task-creator"))
                (deny file-write-unlink (literal "/h/u/jc/workspace/a/skills"))
                (deny file-write-unlink (literal "/h/u/jc/workspace/a"))
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid[^/]*$"))
                """, denied);
        assertTrue(denied.startsWith("(version 1)\n(allow default)\n(deny network*)\n"), denied);
    }

    /** A path with a quote in it stays inside its string in a socket rule, as it does in a file rule. */
    @Test
    void macSocketRulesEscapeTheirPaths() {
        var profile = HarnessSandbox.customAgentMacosProfile(new File("/h/u/w\"s"), "/h/u", List.of(), false, List.of(),
                "/private/t\"mp");
        assertTrue(profile.contains("(allow network-outbound (remote unix-socket (subpath \"/h/u/w\\\"s\")))\n"), profile);
        assertTrue(profile.contains("(allow network-outbound (remote unix-socket (subpath \"/private/t\\\"mp\")))\n"), profile);
        assertTrue(profile.contains("""
                (require-not (subpath "/h/u/w\\"s")) (require-not (subpath "/private/t\\"mp"))))
                (deny file-write-unlink (literal "/private/t\\"mp"))
                """), profile);
    }

    /** One temp folder per write root, in this user's temp folder, under a name short enough to leave a socket path room. */
    @Test
    void aCustomAgentsTempFolderIsNamedAfterItsWriteRoot() {
        var temp = Path.of(System.getProperty("java.io.tmpdir"));
        var a = new File("/h/u/jc/workspace/a");
        assertEquals(temp.resolve("jclaw-%08x".formatted("/h/u/jc/workspace/a".hashCode())), HarnessSandbox.customAgentTempDir(a));
        assertEquals(HarnessSandbox.customAgentTempDir(a), HarnessSandbox.customAgentTempDir(new File("/h/u/jc/workspace/a")));
        assertNotEquals(HarnessSandbox.customAgentTempDir(a), HarnessSandbox.customAgentTempDir(new File("/h/u/jc/workspace/b")));
        assertEquals(14, HarnessSandbox.customAgentTempDir(a).getFileName().toString().length());
    }

    /**
     * JF-682, JF-695: main's exec and a coding harness confined under their keys end their profile with the socket,
     * LaunchServices, signal and attach rules for JClaw's own pid, and each wrap makes folders of the run's own for its
     * JVMs' attach sockets, named after env before the command; under shell.sandbox.network=deny main's run gets none,
     * and may rename or link no socket. The custom agent's run keeps its own rules, which refuse every JVM's attach
     * socket, and its temp folder, made by the wrap and named as TMPDIR. Only the harness's declared socket is
     * reopened: the same socket passed to main's confined run opens nothing. The harness's profile also keeps the run's
     * folder and those above it in place (JF-1567).
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macKeyConfinedRunsEndWithTheSocketSignalAndOwnAttachDeniesAndACustomAgentsKeepsItsOwn() throws Exception {
        // A shell's wrap takes a workspace with its links followed, and macOS's temp folder lies behind one.
        var workspace = session.toRealPath().toFile();
        var temp = HarnessSandbox.customAgentTempDir(workspace);
        var socket = session.resolve("agent.sock");
        var made = new ArrayList<String>();
        ShellSandboxDefaults.reset();
        HarnessSandbox.recordAttachFoldersForTest(made);
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            var mainArgv = HarnessSandbox.wrap(List.of("true"), session.toFile(), List.of(socket.toString()),
                    HarnessSandbox.SHELL_SANDBOX_KEY, false);
            var allowances = new ArrayList<>(new ClaudeAdapter().sandboxAllowances());
            allowances.add(socket.toString());
            var harnessArgv = HarnessSandbox.wrap(List.of("true"), session.toFile(), allowances,
                    HarnessSandbox.ACP_SANDBOX_KEY, false);
            var custom = HarnessSandbox.wrapCustomAgentShell(List.of("true"), workspace, Map.of());
            ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "deny");
            var deniedArgv = HarnessSandbox.wrap(List.of("true"), session.toFile(), List.of(socket.toString()),
                    HarnessSandbox.SHELL_SANDBOX_KEY, false);
            var folders = HarnessSandbox.macUserFolders();
            var mainAttach = runFolderOf(mainArgv, folders);
            var harnessAttach = runFolderOf(harnessArgv, folders);
            // Read after the wraps: once any class in this JVM starts the secrets proxy its trust folder stays, and every
            // profile then ends with that folder's write deny.
            var trust = SecretProxy.trustFolder();
            var trustRule = trust == null ? ""
                    : "(deny file-write* (subpath \"%s\"))\n".formatted(SandboxHiddenRoots.canonical(trust));
            var pid = ProcessHandle.current().pid();
            var home = System.getProperty("user.home");
            var real = socket.toRealPath().toString();
            var runFolders = runFolderRules(folders);

            assertEquals(List.of(mainAttach, harnessAttach), made, "each run gets folders of its own, and none under deny");
            assertNotEquals(mainAttach, harnessAttach);
            assertEquals(List.of("sandbox-exec", "-p", mainArgv.get(2), "/usr/bin/env",
                    "DIRHELPER_USER_DIR_SUFFIX=" + mainAttach, "true"), mainArgv);
            assertEquals(HarnessSandbox.macosProfile(session.toFile(), List.of(socket.toString()), home,
                    SandboxHiddenRoots.confined(), false) + """
                    (deny network-outbound (remote unix-socket))
                    (allow network-outbound (remote unix-socket (path-literal "/private/var/run/mDNSResponder")))
                    (allow network-outbound (remote unix-socket (regex #"^%1$s/%2$s/\\.java_pid[0-9]+$")))
                    (deny file-write-unlink file-link (require-all (vnode-type SOCKET) (require-not (regex #"^%1$s/%2$s/\\.java_pid[0-9]+(\\.tmp)?$"))))
                    %3$s(deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                    (deny lsopen)
                    (deny signal (require-not (target same-sandbox)))
                    (deny network-outbound file-write* file-link (regex #"/\\.java_pid%4$d$"))
                    """.formatted(regexOf(folders.temp()), mainAttach, runFolders, pid) + trustRule, mainArgv.get(2));
            assertEquals(List.of("sandbox-exec", "-p", harnessArgv.get(2), "/usr/bin/env",
                    "DIRHELPER_USER_DIR_SUFFIX=" + harnessAttach, "true"), harnessArgv);
            assertEquals(HarnessSandbox.macosProfile(session.toFile(), allowances, home, SandboxHiddenRoots.confined(), false)
                    + """
                    (deny network-outbound (remote unix-socket))
                    (allow network-outbound (remote unix-socket (path-literal "/private/var/run/mDNSResponder")))
                    (allow network-outbound (remote unix-socket (regex #"^%1$s/%2$s/\\.java_pid[0-9]+$")))
                    (deny file-write-unlink file-link (require-all (vnode-type SOCKET) (require-not (regex #"^%1$s/%2$s/\\.java_pid[0-9]+(\\.tmp)?$"))))
                    %3$s(allow network-outbound (remote unix-socket (path-literal "%4$s")))
                    (deny file-write-unlink (require-any%5$s))
                    %6$s(deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                    (deny lsopen)
                    (deny signal (require-not (target same-sandbox)))
                    (deny network-outbound file-write* file-link (regex #"/\\.java_pid%7$d$"))
                    """.formatted(regexOf(folders.temp()), harnessAttach, runFolders, real, literals(socket.toRealPath()),
                    staysInPlace(workspace.toPath()), pid) + trustRule, harnessArgv.get(2));
            assertEquals(List.of("sandbox-exec", "-p", deniedArgv.get(2), "true"), deniedArgv);
            assertEquals(HarnessSandbox.macosProfile(session.toFile(), List.of(socket.toString()), home,
                    SandboxHiddenRoots.confined(), true) + """
                    (deny file-write-unlink file-link (vnode-type SOCKET))
                    %1$s(deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                    (deny lsopen)
                    (deny signal (require-not (target same-sandbox)))
                    (deny network-outbound file-write* file-link (regex #"/\\.java_pid%2$d$"))
                    """.formatted(runFolders, pid) + trustRule, deniedArgv.get(2));

            var customProfile = custom.argv().get(2);
            var cloneRule = HarnessSandbox.macosProfile(workspace, List.of(), home, HarnessSandbox.customAgentHiddenRoots(), false)
                    .lines().filter(line -> line.startsWith("(deny file-clone ")).findFirst().orElseThrow();
            assertEquals(Map.of("TMPDIR", temp.toString()), custom.env());
            assertTrue(Files.isDirectory(temp), "the wrap makes the folder: " + temp);
            assertTrue(customProfile.endsWith("""
                    (deny file-read* (subpath "%s/.netrc"))
                    %5$s
                    (deny network-outbound (remote unix-socket))
                    (allow network-outbound (remote unix-socket (subpath "%s")))
                    (allow network-outbound (remote unix-socket (subpath "%s")))
                    (allow network-outbound (remote unix-socket (path-literal "/private/var/run/mDNSResponder")))
                    (deny file-write-unlink (require-all (vnode-type DIRECTORY SOCKET) (require-any (subpath "/private/tmp") (subpath "/private/var/folders")) (require-not (subpath "%2$s")) (require-not (subpath "%3$s"))))
                    (deny file-write-unlink (literal "%3$s"))
                    (deny file-write* file-link (subpath "%4$s/skills/skill-creator"))
                    (deny file-write* file-link (subpath "%4$s/skills/jclaw-api"))
                    (deny file-write* file-link (subpath "%4$s/skills/task-creator"))
                    (deny file-write-unlink (literal "%4$s/skills"))
                    (deny file-write-unlink (literal "%4$s"))
                    (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                    (deny lsopen)
                    (deny signal (require-not (target same-sandbox)))
                    (deny network-outbound file-write* file-link (regex #"/\\.java_pid[^/]*$"))
                    """.formatted(home, workspace, temp.toRealPath(), workspace, cloneRule) + trustRule),
                    customProfile);
        } finally {
            Files.deleteIfExists(socket);
            Files.deleteIfExists(temp);
            HarnessSandbox.recordAttachFoldersForTest(null);
            for (var name : made) HarnessSandbox.removeAttachFolders(HarnessSandbox.macUserFolders(), name);
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * The run folders a key-confined macOS wrap made, named by the assignment env makes before the command: a new,
     * empty folder in the user's temp folder that only the operator's user may enter, and a link to the folder it
     * stands in in the cache and user folders.
     */
    private static String runFolderOf(List<String> argv, HarnessSandbox.MacUserFolders folders) throws Exception {
        var assignment = argv.get(4);
        assertTrue(assignment.matches("DIRHELPER_USER_DIR_SUFFIX=jclaw-[0-9a-f]{16}"), argv.toString());
        var name = assignment.substring(26);
        assertRunFolders(folders, name);
        return name;
    }

    private static void assertRunFolders(HarnessSandbox.MacUserFolders folders, String name) throws Exception {
        var temp = folders.temp().resolve(name);
        assertTrue(Files.isDirectory(temp, LinkOption.NOFOLLOW_LINKS), "the wrap makes the folder: " + temp);
        assertEquals("rwx------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(temp, LinkOption.NOFOLLOW_LINKS)));
        try (var entries = Files.list(temp)) {
            assertEquals(List.of(), entries.toList(), temp.toString());
        }
        for (var shared : List.of(folders.cache(), folders.user())) {
            assertEquals(Path.of("."), Files.readSymbolicLink(shared.resolve(name)), shared.toString());
        }
    }

    /** The rule that keeps every run's folders, and the folders above them, where they are, for these folders. */
    private static String runFolderRules(HarnessSandbox.MacUserFolders folders) {
        var shared = List.of(folders.temp(), folders.cache(), folders.user());
        var out = new StringBuilder("(deny file-write-unlink (require-any");
        for (var folder : shared) out.append(" (regex #\"^").append(regexOf(folder)).append("/jclaw-[0-9a-f]+$\")");
        var literals = new LinkedHashSet<String>();
        for (var folder : shared) {
            for (var p = folder; p.getParent() != null; p = p.getParent()) literals.add(p.toString());
        }
        for (var literal : literals) out.append(" (literal \"").append(literal).append("\")");
        return out.append("))\n").toString();
    }

    /** {@code path} as the profile's regex rules name it. */
    private static String regexOf(Path path) {
        return path.toString().replace(".", "\\.");
    }

    /** The rules, in path order, that let nothing make, rename, remove or cover {@code folder} or one above it but the root. */
    private static String staysInPlace(Path folder) {
        return Stream.iterate(folder, p -> p.getParent() != null, Path::getParent).sorted()
                .map("(deny file-write-create file-write-unlink file-mount (literal \"%s\"))\n"::formatted).collect(Collectors.joining());
    }

    /** {@code (literal …)} for {@code path} and each folder above it but the root, as the profile names them. */
    private static String literals(Path path) {
        var out = new StringBuilder();
        for (var p = path; p.getParent() != null; p = p.getParent()) {
            out.append(" (literal \"").append(p).append("\")");
        }
        return out.toString();
    }

    /**
     * JF-695: macOS names the user's folders through getconf, and the wrap reads them without the suffix a run starts
     * with, at their real paths.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macUserFoldersAreTheOnesGetconfNames() throws Exception {
        var named = new ArrayList<Path>();
        for (var variable : List.of("DARWIN_USER_DIR", "DARWIN_USER_TEMP_DIR", "DARWIN_USER_CACHE_DIR")) {
            var getconf = new ProcessBuilder("/usr/bin/getconf", variable).redirectErrorStream(true).start();
            var printed = new String(getconf.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertTrue(getconf.waitFor(Duration.ofSeconds(10)) && getconf.exitValue() == 0, printed);
            named.add(Path.of(printed).toRealPath());
        }
        var folders = HarnessSandbox.macUserFolders();
        assertEquals(named, List.of(folders.user(), folders.temp(), folders.cache()));
        assertTrue(folders.temp().startsWith("/private/var/folders/"), folders.toString());
    }

    /**
     * JF-695: HotSpot, jcmd and libSystem take the temp folder from macOS whatever java.io.tmpdir says, so a JClaw
     * started with another java.io.tmpdir still makes a run's folder where the run's JVMs bind, and nothing in its own.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macARunsFolderIsWhereMacOsNamesTheTempFolderWhateverJavaIoTmpdirSays() throws Exception {
        var tmpdir = System.getProperty("java.io.tmpdir");
        var made = new ArrayList<String>();
        HarnessSandbox.recordAttachFoldersForTest(made);
        try {
            System.setProperty("java.io.tmpdir", session.toString());
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            var wrapped = HarnessSandbox.wrap(List.of("true"), session.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, false);
            System.setProperty("java.io.tmpdir", tmpdir);

            assertEquals(List.of(runFolderOf(wrapped, HarnessSandbox.macUserFolders())), made);
            try (var entries = Files.list(session)) {
                assertEquals(List.of(), entries.toList());
            }
        } finally {
            System.setProperty("java.io.tmpdir", tmpdir);
            HarnessSandbox.recordAttachFoldersForTest(null);
            for (var name : made) HarnessSandbox.removeAttachFolders(HarnessSandbox.macUserFolders(), name);
        }
    }

    /** Three folders standing in for the user's own, in the test's session folder. */
    private HarnessSandbox.MacUserFolders scratchUserFolders() throws Exception {
        // Else the teardown would look for the names made here in the user's real folders, which Linux has none of.
        HarnessSandbox.recordAttachFoldersForTest(null);
        var real = session.toRealPath();
        return new HarnessSandbox.MacUserFolders(Files.createDirectory(real.resolve("0")),
                Files.createDirectory(real.resolve("T")), Files.createDirectory(real.resolve("C")));
    }

    /**
     * JF-695: each run gets a new name, jclaw- and 16 hex digits, an empty folder at it in the temp folder that only the
     * operator's user may enter, and a link to the folder it stands in at it in the cache and user folders.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aRunsFoldersAreAnEmptyPrivateTempFolderAndLinksToTheSharedCacheAndUserFolders() throws Exception {
        var folders = scratchUserFolders();

        var first = HarnessSandbox.newAttachFolder(folders);
        var second = HarnessSandbox.newAttachFolder(folders);

        assertTrue(first.matches("jclaw-[0-9a-f]{16}"), first);
        assertNotEquals(first, second);
        assertRunFolders(folders, first);
        assertRunFolders(folders, second);
        try (var temp = Files.list(folders.temp()); var cache = Files.list(folders.cache())) {
            assertEquals(Set.of(first, second), temp.map(p -> p.getFileName().toString()).collect(Collectors.toUnmodifiableSet()));
            assertEquals(Set.of(first, second), cache.map(p -> p.getFileName().toString()).collect(Collectors.toUnmodifiableSet()));
        }
    }

    /**
     * JF-695: a run whose folders cannot all be made is refused rather than started with one missing, which libSystem
     * would make as a folder the operator cannot remove, and what was made is removed again.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aRunWhoseFoldersCannotBeMadeIsRefusedAndLeavesNoneBehind() throws Exception {
        var folders = scratchUserFolders();
        var noCache = new HarnessSandbox.MacUserFolders(folders.user(), folders.temp(), folders.cache().resolve("gone"));

        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class, () -> HarnessSandbox.newAttachFolder(noCache));

        assertTrue(refused.getMessage().matches(Pattern.quote(
                "sandbox: the run's folders could not be made in %s: %s/".formatted(folders.temp(), noCache.cache()))
                + "jclaw-[0-9a-f]{16}"), refused.getMessage());
        try (var temp = Files.list(folders.temp()); var user = Files.list(folders.user())) {
            assertEquals(List.of(), temp.toList(), "the temp folder made first is gone again");
            assertEquals(List.of(), user.toList());
        }

        var noTemp = new HarnessSandbox.MacUserFolders(folders.user(), folders.temp().resolve("gone"), folders.cache());
        var refusedFirst = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.newAttachFolder(noTemp));
        assertTrue(refusedFirst.getMessage().matches(Pattern.quote(
                "sandbox: the run's folders could not be made in %s: %s/".formatted(noTemp.temp(), noTemp.temp()))
                + "jclaw-[0-9a-f]{16}"), refusedFirst.getMessage());
        try (var cache = Files.list(folders.cache())) {
            assertEquals(List.of(), cache.toList(), "no link is made once the temp folder fails");
        }
    }

    /**
     * JF-695: a run's folders go once its temp folder holds nothing, or only an empty hsperfdata folder; a perf data
     * file a JVM of the run still holds, or any file it left, keeps all three. A link is removed, never followed, and a
     * name no wrap gives, such as a custom agent's temp folder, is refused.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aRunsFoldersAreRemovedOnlyOnceItsTempFolderHoldsNothingOfItsOwn() throws Exception {
        var folders = scratchUserFolders();
        var empty = HarnessSandbox.newAttachFolder(folders);
        var perfDataFolder = HarnessSandbox.newAttachFolder(folders);
        Files.createDirectory(folders.temp().resolve(perfDataFolder).resolve("hsperfdata_operator"));
        var liveJvm = HarnessSandbox.newAttachFolder(folders);
        Files.createDirectories(folders.temp().resolve(liveJvm).resolve("hsperfdata_operator"));
        Files.writeString(folders.temp().resolve(liveJvm).resolve("hsperfdata_operator/4242"), "perf");
        var leftFile = HarnessSandbox.newAttachFolder(folders);
        Files.writeString(folders.temp().resolve(leftFile).resolve("build.tmp"), "kept");
        var plantedLink = HarnessSandbox.newAttachFolder(folders);
        var outside = Files.createDirectory(session.toRealPath().resolve("outside"));
        Files.writeString(outside.resolve("precious"), "kept");
        Files.createSymbolicLink(folders.temp().resolve(plantedLink).resolve("hsperfdata_operator"), outside);
        var linksOnly = HarnessSandbox.newAttachFolder(folders);
        Files.delete(folders.temp().resolve(linksOnly));

        assertTrue(HarnessSandbox.removeAttachFolders(folders, empty));
        assertTrue(HarnessSandbox.removeAttachFolders(folders, perfDataFolder));
        assertFalse(HarnessSandbox.removeAttachFolders(folders, liveJvm));
        assertFalse(HarnessSandbox.removeAttachFolders(folders, leftFile));
        assertTrue(HarnessSandbox.removeAttachFolders(folders, plantedLink));
        assertTrue(HarnessSandbox.removeAttachFolders(folders, linksOnly));
        assertTrue(HarnessSandbox.removeAttachFolders(folders, "jclaw-0000000000000000"), "nothing at the name is removed");

        assertEquals("kept", Files.readString(outside.resolve("precious")), "the link was removed, not followed");
        for (var shared : List.of(folders.temp(), folders.cache(), folders.user())) {
            try (var entries = Files.list(shared)) {
                assertEquals(Set.of(liveJvm, leftFile),
                        entries.map(p -> p.getFileName().toString()).collect(Collectors.toUnmodifiableSet()), shared.toString());
            }
        }
        assertEquals("perf", Files.readString(folders.temp().resolve(liveJvm).resolve("hsperfdata_operator/4242")));
        for (var notARun : List.of("jclaw-0123abcd", "jclaw-0123456789ABCDEF", "jclaw-0123456789abcdef0", "../jclaw-0123456789abcdef")) {
            var refused = assertThrows(IllegalArgumentException.class, () -> HarnessSandbox.removeAttachFolders(folders, notARun));
            assertEquals("not a run's folder: " + notARun, refused.getMessage());
        }
    }

    /**
     * JF-695: the sweep removes the folders of each run they last changed before the cutoff, by the temp folder's own
     * time, its hsperfdata folder's, or once it is gone the links'; a run changed at the cutoff itself or after stays,
     * as does one still holding a file, and a custom agent's temp folder, however old.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void theSweepRemovesOnlyRunsUnchangedSinceTheCutoff() throws Exception {
        var folders = scratchUserFolders();
        var cutoff = Instant.parse("2026-12-01T00:00:00Z");
        var before = FileTime.from(cutoff.minusMillis(1));
        var at = FileTime.from(cutoff);
        var old = newRun(folders, "0000000000000001");
        var atCutoff = newRun(folders, "0000000000000002");
        var perfDataNewer = newRun(folders, "0000000000000003");
        Files.createDirectory(folders.temp().resolve(perfDataNewer).resolve("hsperfdata_operator"));
        var oldWithFile = newRun(folders, "0000000000000004");
        Files.writeString(folders.temp().resolve(oldWithFile).resolve("left.tmp"), "kept");
        var oldLinksOnly = newRun(folders, "0000000000000005");
        Files.delete(folders.temp().resolve(oldLinksOnly));
        var newLinksOnly = newRun(folders, "0000000000000006");
        Files.delete(folders.temp().resolve(newLinksOnly));
        var customAgent = Files.createDirectory(folders.temp().resolve("jclaw-0123abcd"));

        for (var name : List.of(old, perfDataNewer, oldWithFile)) setTime(folders.temp().resolve(name), before);
        setTime(folders.temp().resolve(atCutoff), at);
        setTime(folders.temp().resolve(perfDataNewer).resolve("hsperfdata_operator"), at);
        for (var shared : List.of(folders.cache(), folders.user())) {
            setTime(shared.resolve(oldLinksOnly), before);
            setTime(shared.resolve(newLinksOnly), at);
        }
        setTime(customAgent, before);

        assertEquals(List.of(old, oldLinksOnly), HarnessSandbox.sweepAttachFolders(folders, cutoff));

        try (var temp = Files.list(folders.temp()); var cache = Files.list(folders.cache())) {
            assertEquals(Set.of(atCutoff, perfDataNewer, oldWithFile, "jclaw-0123abcd"),
                    temp.map(p -> p.getFileName().toString()).collect(Collectors.toUnmodifiableSet()));
            assertEquals(Set.of(atCutoff, perfDataNewer, oldWithFile, newLinksOnly),
                    cache.map(p -> p.getFileName().toString()).collect(Collectors.toUnmodifiableSet()));
        }
    }

    /** A run's folders made by hand at a fixed name, as {@code newAttachFolder} makes them, so no sweep it starts races. */
    private static String newRun(HarnessSandbox.MacUserFolders folders, String hex) throws Exception {
        var name = "jclaw-" + hex;
        Files.createDirectory(folders.temp().resolve(name));
        for (var shared : List.of(folders.cache(), folders.user())) Files.createSymbolicLink(shared.resolve(name), Path.of("."));
        return name;
    }

    /** Sets {@code path}'s modified time, a link's own rather than its target's. */
    private static void setTime(Path path, FileTime time) throws Exception {
        Files.getFileAttributeView(path, BasicFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS).setTimes(time, null, null);
    }

    /**
     * JF-695: on macOS env reads the run's leading NAME=value arguments as assignments, so a command whose name holds
     * '=' is refused rather than started as its next argument. An '=' in a later argument is the command's own. Under
     * shell.sandbox.network=deny no env goes before the command, and such a name starts as itself.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macAKeyConfinedRunWhoseCommandNameHoldsAnEqualsSignIsRefused() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class, () -> HarnessSandbox.wrap(
                List.of("/opt/a=b/claude", "--acp"), session.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, false));
        assertEquals("sandbox: a command whose name holds '=' cannot be started confined: [/opt/a=b/claude, --acp]",
                refused.getMessage());

        var wrapped = HarnessSandbox.wrap(List.of("/bin/echo", "a=b"), session.toFile(), List.of(),
                HarnessSandbox.ACP_SANDBOX_KEY, false);
        runFolderOf(wrapped, HarnessSandbox.macUserFolders());
        assertEquals(List.of("/usr/bin/env", wrapped.get(4), "/bin/echo", "a=b"), wrapped.subList(3, wrapped.size()));
        var out = new ProcessBuilder(wrapped).redirectErrorStream(true).start();
        assertEquals("a=b\n", new String(out.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertTrue(out.waitFor(Duration.ofSeconds(30)));

        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "deny");
        var denied = HarnessSandbox.wrap(List.of("/opt/a=b/sh", "-c", "true"), session.toFile(), List.of(),
                HarnessSandbox.SHELL_SANDBOX_KEY, false);
        assertEquals(List.of("/opt/a=b/sh", "-c", "true"), denied.subList(3, denied.size()));
    }

    /** The user's folders the next profile tests name, of the characters a real one holds. */
    private static final HarnessSandbox.MacUserFolders PROFILE_FOLDERS = new HarnessSandbox.MacUserFolders(
            Path.of("/private/var/folders/x1/y.z/0"), Path.of("/private/var/folders/x1/y.z/T"),
            Path.of("/private/var/folders/x1/y.z/C"));

    /**
     * JF-682, JF-695: a key-confined run's profile is the base profile, then every Unix socket refused but
     * mDNSResponder's, the attach sockets in the run's own folder and each declared one; no other socket renamed or
     * linked; no run's folders, declared socket or folder above either renamed or removed; then screen's folders and
     * LaunchServices refused (JF-712), a signal only inside the run and JClaw's own attach socket refused, by its pid.
     * Under network deny the network rule already refuses every socket and the run has no folder of its own, so no
     * socket may be renamed or linked at all: the temp folder it writes to is the one a run with the network connects
     * in.
     */
    @Test
    void macKeyConfinedProfileRefusesSocketsLaunchServicesSignalsAndJclawsAttachSocketLast() {
        var root = new File("/h/u/jc/workspace/a");
        var hidden = List.of(Path.of("/h/u/jc/data"));
        var allowances = List.of(".claude", "/private/tmp/launchd-1/Listeners");
        var attach = "jclaw-00000000000000ff";
        var runFolders = """
                (deny file-write-unlink (require-any (regex #"^/private/var/folders/x1/y\\.z/T/jclaw-[0-9a-f]+$") (regex #"^/private/var/folders/x1/y\\.z/C/jclaw-[0-9a-f]+$") (regex #"^/private/var/folders/x1/y\\.z/0/jclaw-[0-9a-f]+$") (literal "/private/var/folders/x1/y.z/T") (literal "/private/var/folders/x1/y.z") (literal "/private/var/folders/x1") (literal "/private/var/folders") (literal "/private/var") (literal "/private") (literal "/private/var/folders/x1/y.z/C") (literal "/private/var/folders/x1/y.z/0")))
                """;
        var socketsWithNetwork = """
                (deny network-outbound (remote unix-socket))
                (allow network-outbound (remote unix-socket (path-literal "/private/var/run/mDNSResponder")))
                (allow network-outbound (remote unix-socket (regex #"^/private/var/folders/x1/y\\.z/T/jclaw-00000000000000ff/\\.java_pid[0-9]+$")))
                (deny file-write-unlink file-link (require-all (vnode-type SOCKET) (require-not (regex #"^/private/var/folders/x1/y\\.z/T/jclaw-00000000000000ff/\\.java_pid[0-9]+(\\.tmp)?$"))))
                """;
        assertEquals(HarnessSandbox.macosProfile(root, allowances, "/h/u", hidden, false) + socketsWithNetwork + runFolders + """
                (allow network-outbound (remote unix-socket (path-literal "/private/tmp/launchd-1/Listeners")))
                (deny file-write-unlink (require-any (literal "/private/tmp/launchd-1/Listeners") (literal "/private/tmp/launchd-1") (literal "/private/tmp") (literal "/private")))
                (allow network-outbound (remote unix-socket (path-literal "/h/u/.ssh/agent.sock")))
                (deny file-write-unlink (require-any (literal "/h/u/.ssh/agent.sock") (literal "/h/u/.ssh") (literal "/h/u") (literal "/h")))
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid4242$"))
                """, HarnessSandbox.keyConfinedMacosProfile(root, allowances, "/h/u", hidden, false,
                List.of(Path.of("/private/tmp/launchd-1/Listeners"), Path.of("/h/u/.ssh/agent.sock")), PROFILE_FOLDERS,
                attach, 4242L));
        assertEquals(HarnessSandbox.macosProfile(root, List.of(), "/h/u", hidden, false) + socketsWithNetwork + runFolders + """
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid7$"))
                """, HarnessSandbox.keyConfinedMacosProfile(root, List.of(), "/h/u", hidden, false, List.of(),
                PROFILE_FOLDERS, attach, 7L));
        assertEquals(HarnessSandbox.macosProfile(root, allowances, "/h/u", hidden, true) + """
                (deny file-write-unlink file-link (vnode-type SOCKET))
                """ + runFolders + """
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid4242$"))
                """, HarnessSandbox.keyConfinedMacosProfile(root, allowances, "/h/u", hidden, true,
                List.of(Path.of("/private/tmp/launchd-1/Listeners")), PROFILE_FOLDERS, null, 4242L));
        var quoted = HarnessSandbox.keyConfinedMacosProfile(root, List.of(), "/h/u", hidden, false,
                List.of(Path.of("/h/u/a\"b.sock")), PROFILE_FOLDERS, attach, 1L);
        assertTrue(quoted.contains("""
                (allow network-outbound (remote unix-socket (path-literal "/h/u/a\\"b.sock")))
                (deny file-write-unlink (require-any (literal "/h/u/a\\"b.sock") (literal "/h/u") (literal "/h")))
                """),
                quoted);
    }

    /**
     * JF-695: the user's folders are named in regex rules, so one holding a character those rules would read as
     * syntax, one that is relative or the root, or one not written in its normal form, whose rules would name another
     * folder than the one libSystem uses, builds no profile, and the run is refused rather than started with a rule
     * that names another folder. The characters a real one holds pass. The run's own folder is named exactly when the
     * network is allowed, and only as a wrap names it.
     */
    @Test
    void aKeyConfinedProfileRefusesAFolderItsRulesCannotName() {
        var root = new File("/h/u/jc/workspace/a");
        for (var bad : List.of("/private/var/folders/x y/T", "/private/var/folders/x(y)/T", "/private/var/folders/x\"y/T",
                "private/var/folders/T", "/", "", "/private/var/folders/x1/../T", "/private/var/folders/./T")) {
            for (var folders : List.of(
                    new HarnessSandbox.MacUserFolders(PROFILE_FOLDERS.user(), Path.of(bad), PROFILE_FOLDERS.cache()),
                    new HarnessSandbox.MacUserFolders(PROFILE_FOLDERS.user(), PROFILE_FOLDERS.temp(), Path.of(bad)),
                    new HarnessSandbox.MacUserFolders(Path.of(bad), PROFILE_FOLDERS.temp(), PROFILE_FOLDERS.cache()))) {
                var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class, () -> HarnessSandbox.keyConfinedMacosProfile(
                        root, List.of(), "/h/u", List.of(), false, List.of(), folders, "jclaw-0123456789abcdef", 1L), bad);
                assertEquals("sandbox: the folder %s is not a path the profile can name".formatted(bad), refused.getMessage());
            }
        }
        var named = new HarnessSandbox.MacUserFolders(Path.of("/private/var/folders/A_b-9/c.d/0"),
                Path.of("/private/var/folders/A_b-9/c.d/T"), Path.of("/private/var/folders/A_b-9/c.d/C"));
        assertTrue(HarnessSandbox.keyConfinedMacosProfile(root, List.of(), "/h/u", List.of(), false, List.of(), named,
                "jclaw-0123456789abcdef", 1L)
                .contains("(regex #\"^/private/var/folders/A_b-9/c\\.d/T/jclaw-0123456789abcdef/\\.java_pid[0-9]+$\")"));

        for (var wrong : Arrays.asList(new Object[]{false, null}, new Object[]{true, "jclaw-0123456789abcdef"},
                new Object[]{false, "jclaw-00ff"}, new Object[]{false, "jclaw-0123456789ABCDEF"},
                new Object[]{false, "jclaw-0123456789abcdef/.."})) {
            var name = (String) wrong[1];
            var refused = assertThrows(IllegalArgumentException.class, () -> HarnessSandbox.keyConfinedMacosProfile(root,
                    List.of(), "/h/u", List.of(), (Boolean) wrong[0], List.of(), named, name, 1L));
            assertEquals("a run's own folder is named jclaw- and 16 hex digits, with the network alone: " + name,
                    refused.getMessage());
        }
    }

    /**
     * A harness declares a socket by listing it among its allowances: an entry that is a Unix socket as the run starts,
     * absolute or under $HOME, reached directly or through a link, counts once, at its real path, whether or not a
     * server still listens there. A folder, a file and a path nothing is at declare none.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aHarnessDeclaresASocketByListingOne() throws Exception {
        // Not the real path: on macOS /private/var/folders/... leaves the socket too long a name.
        var home = session;
        var socket = home.resolve("agent.sock");
        Files.createDirectory(home.resolve(".claude"));
        Files.writeString(home.resolve(".claude.json"), "{}");
        Files.createSymbolicLink(home.resolve("link.sock"), socket);
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));

            assertEquals(List.of(socket.toRealPath()), HarnessSandbox.declaredSockets(
                    List.of(".claude", ".claude.json", "missing.sock", "agent.sock", socket.toString(), "link.sock"),
                    home.toString()));
            assertEquals(List.of(), HarnessSandbox.declaredSockets(new ClaudeAdapter().sandboxAllowances(), home.toString()));
            assertEquals(List.of(), HarnessSandbox.declaredSockets(List.of(), home.toString()));
        }
        try {
            assertEquals(List.of(socket.toRealPath()), HarnessSandbox.declaredSockets(List.of("agent.sock"), home.toString()),
                    "a socket file its server no longer listens at still declares itself");
        } finally {
            Files.deleteIfExists(socket);
        }
        assertEquals(List.of(), HarnessSandbox.declaredSockets(List.of("agent.sock"), home.toString()),
                "a socket that is gone declares nothing");
    }

    /** With the override in place of the sandbox, the argv and the environment come back as given. */
    @Test
    void theCustomAgentPassthroughOverrideStartsTheCommandAsGiven() {
        ShellSandboxDefaults.resetUnconfined();
        try {
            var environment = Map.of("PATH", "/usr/bin:/bin", "LD_PRELOAD", "/w/jf707.so");
            assertEquals(new HarnessSandbox.ConfinedShell(List.of("true"), environment),
                    HarnessSandbox.wrapCustomAgentShell(List.of("true"), session.toFile(), environment));
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    /** Where shell.sandbox does not confine the run, nothing outside a sandbox runs, so the start is as given. */
    @Test
    void theKeyConfinedShellOutsideTheKeyStartsTheCommandAsGiven() {
        ShellSandboxDefaults.reset();
        var environment = Map.of("PATH", "/usr/bin:/bin", "LD_PRELOAD", "/w/jf707.so");
        assertEquals(new HarnessSandbox.ConfinedShell(List.of("true"), environment),
                HarnessSandbox.wrapKeyConfinedShell(List.of("true"), session.toFile(), false, environment));
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "untrusted");
        try {
            assertEquals(new HarnessSandbox.ConfinedShell(List.of("true"), environment),
                    HarnessSandbox.wrapKeyConfinedShell(List.of("true"), session.toFile(), true, environment),
                    "an operator-origin run under untrusted is not confined");
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * Under shell.sandbox on Linux the run is the argv {@link HarnessSandbox#wrap} gives the command as it starts
     * inside, and bwrap starts with JClaw's loader variables, the command's set inside (JF-707).
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void linuxKeyConfinedShellSetsTheCommandsLoaderVariablesInsideTheSandbox() {
        var a = HarnessSandbox.availability();
        Assumptions.assumeTrue(a.available() && a.mechanism().equals("bwrap"),
                "no working bwrap here: " + a);
        ShellSandboxDefaults.reset();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        try {
            var argv = List.of("/bin/sh", "-c", "true");
            var environment = Map.of("PATH", "/usr/bin:/bin", "LD_PRELOAD", "/w/jf707.so");
            var inside = HarnessSandbox.withStartVariablesInside(argv, environment, SubprocessEnv.filteredHostEnv());
            var confined = HarnessSandbox.wrapKeyConfinedShell(argv, session.toFile(), false, environment);
            assertEquals(new HarnessSandbox.ConfinedShell(HarnessSandbox.wrap(inside.argv(), session.toFile(), List.of(),
                    HarnessSandbox.SHELL_SANDBOX_KEY, false), inside.environment()), confined);
            assertEquals(SubprocessEnv.filteredHostEnv().get("LD_PRELOAD"), confined.env().get("LD_PRELOAD"),
                    "bwrap keeps JClaw's own value");
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * On macOS sandbox-exec is a platform binary, for which dyld drops the DYLD_ variables, so the command's
     * environment starts it as given and the command is the argv's tail.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macKeyConfinedShellStartsWithTheCommandsWholeEnvironment() throws Exception {
        ShellSandboxDefaults.reset();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        try {
            var environment = Map.of("PATH", "/usr/bin:/bin", "DYLD_INSERT_LIBRARIES", "/w/jf707.dylib");
            var confined = HarnessSandbox.wrapKeyConfinedShell(List.of("true"), session.toRealPath().toFile(), false,
                    environment);
            var argv = confined.argv();
            assertEquals(List.of("sandbox-exec", "true"), List.of(argv.getFirst(), argv.getLast()), "argv=" + argv);
            assertFalse(argv.contains("DYLD_INSERT_LIBRARIES=/w/jf707.dylib"), "argv=" + argv);
            assertEquals(environment, confined.env());
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    /** Only absolute entries strictly below home on a segment boundary are reopened, once each. */
    @Test
    void homeReadReopensKeepsOnlyEntriesBelowHome() {
        assertEquals(List.of("/h/x/.local/bin"),
                HarnessSandbox.homeReadReopens("/h/x/.local/bin:/h/x:/h/xy/bin:bin::/h/x/.local/bin:/usr/bin", "/h/x"));
        assertEquals(List.of("/h/x/.local/bin"), HarnessSandbox.homeReadReopens("/h/x/:/h/x/.local/bin/", "/h/x/"));
        assertEquals(List.of(), HarnessSandbox.homeReadReopens("/h/x/../y/bin", "/h/x"), "normalized first");
        assertEquals(List.of(), HarnessSandbox.homeReadReopens("", "/h/x"));
        assertEquals(List.of(), HarnessSandbox.homeReadReopens(null, "/h/x"));
    }

    /** The operator's folders join PATH's under the same rule: strictly below home, once each, PATH first. */
    @Test
    void homeReadReopensTakesTheOperatorsFoldersAfterPathUnderTheSameRule() {
        assertEquals(List.of("/h/x/.local/bin", "/h/x/.local/share/uv"),
                HarnessSandbox.homeReadReopens("/h/x/.local/bin:/usr/bin", "/h/x",
                        List.of("/h/x/.local/share/uv", "/h/x", "/etc", "/h/x/.local/share/uv")));
        assertEquals(List.of("/h/x/tools"), HarnessSandbox.homeReadReopens(null, "/h/x", List.of("/h/x/tools")));
    }

    /** shell.sandbox.homeReads takes folders inside home and says why it refuses anything else. */
    @Test
    void theHomeReadsKeyTakesFoldersInsideHomeOnly() {
        var key = HarnessSandbox.HOME_READS_KEY;
        var home = System.getProperty("user.home");
        assertNull(HarnessSandbox.rejectionFor(key, ""));
        assertNull(HarnessSandbox.rejectionFor(key, "~/.local/share/uv, " + home + "/tools,"));
        assertEquals("shell.sandbox.homeReads: 'tools' is not an absolute folder: start it with / or ~/.",
                HarnessSandbox.rejectionFor(key, "tools"));
        assertEquals("shell.sandbox.homeReads: '/etc' is not a folder inside your home folder (" + home + ").",
                HarnessSandbox.rejectionFor(key, "~/ok, /etc"));
        assertEquals("shell.sandbox.homeReads: '~/../x' is not a folder inside your home folder (" + home + ").",
                HarnessSandbox.rejectionFor(key, "~/../x"));
        assertEquals("shell.sandbox.homeReads: '" + home + "' is not a folder inside your home folder (" + home + ").",
                HarnessSandbox.rejectionFor(key, home));
        assertEquals("shell.sandbox.homeReads: '~/.ssh/keys' is inside ~/.ssh, which sandboxed commands never read.",
                HarnessSandbox.rejectionFor(key, "~/.ssh/keys"));
        assertEquals("shell.sandbox.homeReads: '~/a\"b' has a quote, a backslash or a control character.",
                HarnessSandbox.rejectionFor(key, "~/a\"b"));
    }

    /** An entry through a symlink adds its canonical path when that is also below home, and only then. */
    @Test
    void homeReadReopensAddsACanonicalPathBelowHome() throws Exception {
        var base = SandboxHiddenRoots.canonical(session);
        var home = Files.createDirectories(base.resolve("home"));
        var real = Files.createDirectories(home.resolve("real/bin"));
        Files.createSymbolicLink(home.resolve("link"), real.getParent());
        var outside = Files.createDirectories(base.resolve("outside/bin"));
        Files.createSymbolicLink(home.resolve("away"), outside.getParent());

        assertEquals(List.of(home.resolve("link/bin").toString(), real.toString(), home.resolve("away/bin").toString()),
                HarnessSandbox.homeReadReopens(home.resolve("link/bin") + ":" + real + ":" + home.resolve("away/bin"),
                        home.toString()));
    }

    /** A script in a $HOME directory on PATH still runs under a custom agent's profile, which hides the rest of $HOME. */
    @Test
    @EnabledOnOs(OS.MAC)
    void macCustomAgentProfileRunsAScriptFromAHomePathEntry() throws Exception {
        var home = System.getProperty("user.home");
        var scratch = Files.createDirectories(Path.of(home, "jclaw-jf165-" + UUID.randomUUID()));
        try {
            var bin = Files.createDirectories(scratch.resolve("bin"));
            var script = Files.writeString(bin.resolve("probe.sh"), "#!/bin/sh\necho ran\n");
            assertTrue(script.toFile().setExecutable(true));
            var hiddenFile = Files.writeString(scratch.resolve("hidden.txt"), "hidden");
            var profile = HarnessSandbox.macosProfile(session.toFile(), List.of(), home, SandboxHiddenRoots.current(),
                    false, HarnessSandbox.homeReadReopens(bin + ":/usr/bin:/bin", home));
            var proc = new ProcessBuilder("sandbox-exec", "-p", profile, "/bin/sh", "-c",
                    "'%s' && { cat '%s' 2>/dev/null || echo HIDDEN; }".formatted(script, hiddenFile))
                    .directory(session.toFile()).redirectErrorStream(true).start();
            var out = new String(proc.getInputStream().readAllBytes());
            assertTrue(proc.waitFor(Duration.ofSeconds(30)), "the run finished");
            assertEquals(0, proc.exitValue(), out);
            assertEquals("ran\nHIDDEN\n", out);
        } finally {
            deleteTree(scratch);
        }
    }

    /**
     * JF-387: a homeReads folder bound back after the $HOME tmpfs brings back every secret folder inside it, so each
     * such secret is hidden again after every bind, as macOS denies them last.
     */
    @Test
    void linuxHidesASecretFolderInsideAnAllowedHomeFolderAgain() throws Exception {
        var home = Files.createTempDirectory("jf387-home");
        try {
            var gcloud = Files.createDirectories(home.resolve(".config/gcloud"));
            var argv = HarnessSandbox.linuxArgv(List.of("/bin/sh", "-c", "true"), home.resolve("ws").toFile(),
                    List.of(home.resolve(".config").toString()), home.toString(), List.of(), false);

            int bind = indexOfPair(argv, "--ro-bind-try", SandboxHiddenRoots.canonical(home.resolve(".config")).toString());
            int mask = indexOfPair(argv, "--tmpfs", SandboxHiddenRoots.canonical(gcloud).toString());
            assertTrue(bind >= 0, "the allowed folder is bound, argv=" + argv);
            assertTrue(mask > bind, "the secret folder is hidden after the folder holding it, argv=" + argv);
            assertEquals(List.of("/bin/sh", "-c", "true"), argv.subList(argv.size() - 3, argv.size()));
        } finally {
            deleteTree(home);
        }
    }

    @Test
    void linuxCoversASecretFileInsideAnAllowedHomeFolderWithDevNull() throws Exception {
        var home = Files.createTempDirectory("jf387-home");
        try {
            var gcloud = home.resolve(".config/gcloud");
            Files.createDirectories(gcloud.getParent());
            Files.writeString(gcloud, "not a folder");
            var argv = HarnessSandbox.linuxArgv(List.of("/bin/sh", "-c", "true"), home.resolve("ws").toFile(),
                    List.of(home.resolve(".config").toString()), home.toString(), List.of(), false);

            var masked = SandboxHiddenRoots.canonical(gcloud).toString();
            int at = argv.indexOf(masked);
            assertTrue(at >= 2, "argv=" + argv);
            assertEquals(List.of("--ro-bind", "/dev/null", masked), argv.subList(at - 2, at + 1));
        } finally {
            deleteTree(home);
        }
    }

    @Test
    void linuxAddsNoMountForASecretThatDoesNotExist() throws Exception {
        var home = Files.createTempDirectory("jf387-home");
        try {
            Files.createDirectories(home.resolve(".config"));
            var withSecretAbsent = HarnessSandbox.linuxArgv(List.of("/bin/sh", "-c", "true"), home.resolve("ws").toFile(),
                    List.of(home.resolve(".config").toString()), home.toString(), List.of(), false);

            assertFalse(withSecretAbsent.contains(SandboxHiddenRoots.canonical(home.resolve(".config/gcloud")).toString()),
                    "nothing to hide, and a mount point bwrap cannot create would stop the run: " + withSecretAbsent);
        } finally {
            deleteTree(home);
        }
    }

    /**
     * bwrap applies mounts in argument order and a tmpfs over an ancestor hides every earlier
     * bind beneath it, so a write root under $HOME is reachable only if it is bound after the
     * $HOME tmpfs. Pinned on every host because no Linux test can run the real thing here.
     */
    @Test
    void linuxBindsTheWriteRootAfterTheHomeTmpfs() {
        var home = System.getProperty("user.home");
        var writeRoot = Path.of(home, "workspace", "agent").toFile();
        var argv = keyConfinedLinuxArgv(List.of("/bin/sh", "-c", "true"), writeRoot, List.of("/opt/state"),
                HarnessSandbox.ACP_SANDBOX_KEY);

        int homeTmpfs = indexOfPair(argv, "--tmpfs", home);
        assertTrue(homeTmpfs >= 0, "the $HOME tmpfs is missing, argv=" + argv);
        assertTrue(indexOfPair(argv, "--bind", SandboxHiddenRoots.canonical(writeRoot.toPath()).toString()) > homeTmpfs,
                "the write-root bind must follow the $HOME tmpfs, argv=" + argv);
        assertTrue(indexOfPair(argv, "--ro-bind-try", SandboxHiddenRoots.canonical("/opt/state").toString()) > homeTmpfs,
                "allowances must follow the $HOME tmpfs, argv=" + argv);
        assertEquals(List.of("/bin/sh", "-c", "true"), argv.subList(argv.size() - 3, argv.size()));
    }

    /**
     * Deny unshares the network for a native tool's run and changes nothing else, while allow, blank and
     * a coding harness (the key the adapter overload passes) keep it: the harness needs its model API.
     */
    @Test
    void linuxUnsharesTheNetworkOnlyForANativeToolRunUnderDeny() {
        ShellSandboxDefaults.reset();
        try {
            var command = List.of("/bin/sh", "-c", "true");
            var root = session.toFile();
            var harnessAllowances = new ClaudeAdapter().sandboxAllowances();
            var open = keyConfinedLinuxArgv(command, root, List.of(), HarnessSandbox.SHELL_SANDBOX_KEY);
            var harness = keyConfinedLinuxArgv(command, root, harnessAllowances, HarnessSandbox.ACP_SANDBOX_KEY);
            assertFalse(open.contains("--unshare-net"), "blank means allow, argv=" + open);
            assertFalse(harness.contains("--unshare-net"), "argv=" + harness);

            ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "allow");
            assertEquals(open, keyConfinedLinuxArgv(command, root, List.of(), HarnessSandbox.SHELL_SANDBOX_KEY));

            ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "deny");
            var cut = new ArrayList<>(open);
            cut.add(cut.indexOf("--unshare-pid"), "--unshare-net");
            assertEquals(cut, keyConfinedLinuxArgv(command, root, List.of(), HarnessSandbox.SHELL_SANDBOX_KEY));
            assertEquals(harness, keyConfinedLinuxArgv(command, root, harnessAllowances, HarnessSandbox.ACP_SANDBOX_KEY),
                    "a coding harness keeps the network under deny");
        } finally {
            ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "");
            ShellSandboxDefaults.reset();
        }
    }

    /** The Seatbelt network deny is one rule, added only when asked; every file rule is unchanged. */
    @Test
    void macProfileDeniesTheNetworkOnlyWhenAsked() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw");
        var writeRoot = root.resolve("workspace/main").toFile();
        var open = HarnessSandbox.macosProfile(writeRoot, List.of(), "/Users/operator", stateOf(root), false);
        assertFalse(open.contains("(deny network*)"), open);
        assertEquals(open.replace("(allow default)\n", "(allow default)\n(deny network*)\n"),
                HarnessSandbox.macosProfile(writeRoot, List.of(), "/Users/operator", stateOf(root), true));
    }

    /** A key-confined run's argv as a host with a procfs of its own and no runtime folder gives it. */
    private static List<String> keyConfinedLinuxArgv(List<String> argv, File root, List<String> allowances, String key) {
        return HarnessSandbox.linuxArgv(argv, root, allowances, key, List.of(), HarnessSandbox.LinuxPids.OWN);
    }

    private static int indexOfPair(List<String> argv, String flag, String value) {
        for (int i = 0; i + 1 < argv.size(); i++) {
            if (flag.equals(argv.get(i)) && value.equals(argv.get(i + 1))) return i;
        }
        return -1;
    }

    /** A fake install at {@code root}: its state directories, canonical as production passes them. */
    private static List<Path> stateOf(Path root) {
        return List.of(root.resolve("data"), root.resolve("certs"), root.resolve("conf"), root.resolve("logs"));
    }

    /**
     * JCLAW-1452 AC3: the $HOME tmpfs hides a checkout under the home directory but nothing
     * outside it, so data/, certs/, conf/ and logs/ each get their own tmpfs, after the $HOME one,
     * in both layouts. The write root outside them is still bound.
     */
    @Test
    void linuxHidesJClawStateWhetherOrNotTheCheckoutIsUnderHome() {
        var base = SandboxHiddenRoots.canonical(session);
        var home = base.resolve("home/operator");
        for (var root : List.of(home.resolve("jclaw"), base.resolve("opt/jclaw"))) {
            var writeRoot = root.resolve("workspace/main");
            var argv = HarnessSandbox.linuxArgv(List.of("/bin/sh", "-c", "true"), writeRoot.toFile(),
                    List.of(".claude"), home.toString(), stateOf(root), false);

            int homeTmpfs = indexOfPair(argv, "--tmpfs", home.toString());
            assertTrue(homeTmpfs >= 0, "the $HOME tmpfs is missing, argv=" + argv);
            for (var hidden : stateOf(root)) {
                assertTrue(indexOfPair(argv, "--tmpfs", hidden.toString()) > homeTmpfs,
                        hidden + " must get a tmpfs after the $HOME one, argv=" + argv);
            }
            assertTrue(indexOfPair(argv, "--bind", writeRoot.toString()) > homeTmpfs,
                    "the write root must still be bound, argv=" + argv);
            assertEquals(List.of("/bin/sh", "-c", "true"), argv.subList(argv.size() - 3, argv.size()));
        }
    }

    /** Started as root (the container), bwrap makes no user namespace and needs CAP_SYS_ADMIN, which Docker drops: it must be asked for one. */
    @Test
    void aRootBwrapAsksForItsOwnUserNamespace() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw").toFile();
        var asRoot = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/root", List.of(), false, true);
        var notRoot = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), false, false);
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--ro-bind", "/", "/"), asRoot.subList(0, 7));
        assertEquals(List.of("bwrap", "--ro-bind", "/", "/"), notRoot.subList(0, 4));
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                "--tmpfs", "/tmp", "true"), HarnessSandbox.BWRAP_PROBE_AS_ROOT);
        assertEquals(List.of("bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                "--tmpfs", "/tmp", "true"), HarnessSandbox.BWRAP_PROBE);
    }

    /**
     * A confined run's bwrap is asked for a user namespace even when not root, which a setuid bwrap would otherwise
     * not make; a root argv already asks and is not asked twice. The base argv asks for none.
     */
    @Test
    void linuxAConfinedRunsArgvAlwaysAsksForItsOwnUserNamespace() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw").toFile();
        var notRoot = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), true, false);
        var asRoot = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/root", List.of(), true, true);

        var expected = new ArrayList<>(notRoot);
        expected.add(1, "--unshare-user");
        assertEquals(expected, HarnessSandbox.inOwnUserNamespace(notRoot));
        assertEquals(List.of("bwrap", "--unshare-user", "--unshare-net", "--ro-bind", "/", "/"),
                HarnessSandbox.inOwnUserNamespace(notRoot).subList(0, 6));
        assertEquals(asRoot, HarnessSandbox.inOwnUserNamespace(asRoot));
        assertFalse(notRoot.contains("--unshare-user"), notRoot.toString());
    }

    /**
     * A confined run is in a PID namespace and a session of its own, where a signal finds no process outside it by
     * pid or through the process group JClaw started it in: --unshare-pid and --new-session go before the mounts, and
     * --proc /proc is then that namespace's procfs, or is left out where the kernel refuses one. The base argv in
     * JClaw's own namespace has none of these changes, nor the check of its mounts ahead of the command.
     */
    @Test
    void linuxAConfinedRunsArgvIsInItsOwnPidNamespaceAndSession() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw").toFile();
        var shared = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), true, true,
                List.of());
        var own = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), true, true,
                List.of(), HarnessSandbox.LinuxPids.OWN);
        var underOuterProc = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), true,
                true, List.of(), HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC);

        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-net", "--unshare-pid",
                "--new-session", "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--proc", "/proc",
                "--tmpfs", real("/home/operator")), own.subList(0, 18));
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-net", "--unshare-pid",
                "--new-session", "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp",
                "--tmpfs", real("/home/operator")), underOuterProc.subList(0, 16));
        var ownWithoutTheFlags = new ArrayList<>(MountCheckFixture.withoutCheck(own));
        ownWithoutTheFlags.removeAll(List.of("--unshare-pid", "--new-session"));
        assertEquals(shared, ownWithoutTheFlags);
        var outerWithProcBack = new ArrayList<>(MountCheckFixture.withoutCheck(underOuterProc));
        outerWithProcBack.removeAll(List.of("--unshare-pid", "--new-session"));
        outerWithProcBack.addAll(12, List.of("--proc", "/proc"));
        assertEquals(shared, outerWithProcBack);
        assertEquals(shared, HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), true,
                true, List.of(), HarnessSandbox.LinuxPids.SHARED));

    }

    /**
     * JF-682: a coding run and main's exec confined under their keys are in a user namespace, a PID namespace and a
     * session of their own, as a custom agent's run is, so JClaw's pid means nothing to them and /proc/<pid>/root of
     * a process outside is refused. Their runtime folders come right after /proc, before the $HOME tmpfs, and an
     * allowance, a socket a harness declares included, is bound back after both.
     */
    @Test
    void linuxAKeyConfinedRunIsInNamespacesOfItsOwnWithItsOwnRuntimeFolders() {
        var ownRuntime = List.of("--tmpfs", "/run");
        var home = System.getProperty("user.home");
        for (var key : List.of(HarnessSandbox.SHELL_SANDBOX_KEY, HarnessSandbox.ACP_SANDBOX_KEY)) {
            var own = HarnessSandbox.linuxArgv(List.of("true"), session.toFile(), List.of("/run/user/1000/agent.sock"), key,
                    ownRuntime, HarnessSandbox.LinuxPids.OWN);
            assertEquals(List.of("bwrap", "--unshare-user"), own.subList(0, 2), key + ", argv=" + own);
            int rootBind = own.indexOf("--ro-bind");
            assertEquals(List.of("--unshare-pid", "--new-session"), own.subList(rootBind - 2, rootBind), key + ", argv=" + own);
            int proc = indexOfPair(own, "--proc", "/proc");
            assertEquals(List.of("--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--proc", "/proc", "--tmpfs", "/run",
                    "--tmpfs", home), own.subList(rootBind, proc + 6), key + ", argv=" + own);
            int declared = indexOfPair(own, "--ro-bind-try", "/run/user/1000/agent.sock");
            assertTrue(declared > proc + 6, key + ": the declared socket is bound after /run's and $HOME's tmpfs, argv=" + own);

            var underOuterProc = HarnessSandbox.linuxArgv(List.of("true"), session.toFile(), List.of(), key, ownRuntime,
                    HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC);
            assertEquals(-1, indexOfPair(underOuterProc, "--proc", "/proc"), key + ", argv=" + underOuterProc);
            assertTrue(underOuterProc.containsAll(List.of("--unshare-pid", "--new-session")), key + ", argv=" + underOuterProc);
        }
    }

    /**
     * The launch that picks a custom agent's PID namespace is the readiness probe as that run starts: in a user
     * namespace, a PID namespace and a session of its own, first with a procfs of its own, then without one.
     */
    @Test
    void thePidNamespaceProbeIsTheReadinessProbeInItsOwnNamespacesAndSession() {
        assertEquals(List.of("bwrap", "--unshare-user", "--unshare-pid", "--new-session", "--ro-bind", "/", "/",
                "--dev", "/dev", "--proc", "/proc", "--tmpfs", "/tmp", "true"),
                HarnessSandbox.pidNamespaceProbe(HarnessSandbox.LinuxPids.OWN, false));
        assertEquals(List.of("bwrap", "--unshare-user", "--unshare-pid", "--new-session", "--ro-bind", "/", "/",
                "--dev", "/dev", "--tmpfs", "/tmp", "true"),
                HarnessSandbox.pidNamespaceProbe(HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC, false));
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-pid", "--new-session",
                "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc", "--tmpfs", "/tmp", "true"),
                HarnessSandbox.pidNamespaceProbe(HarnessSandbox.LinuxPids.OWN, true));
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-pid", "--new-session",
                "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "true"),
                HarnessSandbox.pidNamespaceProbe(HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC, true));
    }

    /**
     * A confined Linux run gets empty runtime folders of its own, where the services outside it keep their control
     * sockets. The mounts sit between /proc and the $HOME tmpfs, and the base argv has none.
     */
    @Test
    void linuxAConfinedRunsArgvHidesTheRuntimeFoldersBeforeTheHomeTmpfs() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw").toFile();
        var plain = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), false, false);
        var ownRuntime = List.of("--tmpfs", "/run", "--ro-bind-try", "/run/systemd/resolve/stub-resolv.conf",
                "/run/systemd/resolve/stub-resolv.conf");
        var custom = HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), false, false,
                ownRuntime);

        assertEquals(List.of("bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--proc", "/proc",
                "--tmpfs", "/run", "--ro-bind-try", "/run/systemd/resolve/stub-resolv.conf",
                "/run/systemd/resolve/stub-resolv.conf", "--tmpfs", real("/home/operator")), custom.subList(0, 17));
        var without = new ArrayList<>(custom);
        without.subList(10, 15).clear();
        assertEquals(plain, without);
        assertEquals(plain, HarnessSandbox.linuxArgv(List.of("true"), root, List.of(), "/home/operator", List.of(), false,
                false, List.of()));
        assertEquals(-1, indexOfPair(plain, "--tmpfs", "/run"), "the base argv keeps /run, argv=" + plain);
    }

    /**
     * Each runtime folder gets a tmpfs, and only what a command needs from under one comes back, read-only:
     * the file /etc/resolv.conf points at and the PATH folders, once each. A path that merely starts with the
     * same letters, the folder itself, a relative entry and anything outside are left alone.
     */
    @Test
    void linuxOwnRuntimeBringsBackOnlyTheResolverFileAndPathFoldersUnderARuntimeFolder() {
        assertEquals(List.of("--tmpfs", "/run"), HarnessSandbox.linuxOwnRuntime(List.of("/run"), null, null));
        assertEquals(List.of(), HarnessSandbox.linuxOwnRuntime(List.of(), "/run/systemd/resolve/stub-resolv.conf", "/run/bin"));
        assertEquals(List.of("--tmpfs", "/run"),
                HarnessSandbox.linuxOwnRuntime(List.of("/run"), "/etc/resolv.conf", "/usr/bin:/bin"),
                "a resolver file and a PATH outside /run need nothing brought back");
        assertEquals(List.of("--tmpfs", "/run",
                        "--ro-bind-try", "/run/systemd/resolve/stub-resolv.conf", "/run/systemd/resolve/stub-resolv.conf",
                        "--ro-bind-try", "/run/current-system/sw/bin", "/run/current-system/sw/bin",
                        "--ro-bind-try", "/run/wrappers/bin", "/run/wrappers/bin"),
                HarnessSandbox.linuxOwnRuntime(List.of("/run"), "/run/systemd/resolve/stub-resolv.conf",
                        "/run/current-system/sw/bin:/usr/bin::/run/wrappers/bin/:/run/current-system/sw/bin:/run:/runner/bin:run/bin:/run/../opt/bin"));
        assertEquals(List.of("--tmpfs", "/run", "--tmpfs", "/var/run",
                        "--ro-bind-try", "/var/run/NetworkManager/resolv.conf", "/var/run/NetworkManager/resolv.conf"),
                HarnessSandbox.linuxOwnRuntime(List.of("/run", "/var/run"), "/var/run/NetworkManager/resolv.conf", null));
    }

    /** A write root above data/ (a coding run continuing in the checkout itself) is bound first, so data/'s tmpfs still covers it. */
    @Test
    void linuxHidesStateInsideAnAncestorWriteRoot() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw");
        var argv = HarnessSandbox.linuxArgv(List.of("true"), root.toFile(), List.of(), "/home/operator",
                stateOf(root), false);
        int bind = indexOfPair(argv, "--bind", root.toString());
        assertTrue(bind >= 0, "argv=" + argv);
        for (var hidden : stateOf(root)) {
            assertTrue(indexOfPair(argv, "--tmpfs", hidden.toString()) > bind,
                    hidden + " must be hidden after the ancestor bind that would re-expose it, argv=" + argv);
        }
    }

    /** A home read is bound read-only: only the write root gets a read-write bind, so a homeReads folder cannot be written. */
    @Test
    void linuxBindsEveryAllowanceReadOnlyAndOnlyTheWriteRootReadWrite() {
        var home = "/home/operator";
        var writeRoot = new File(home + "/workspace/agent");
        var reads = List.of(home + "/tools", home + "/notes");
        var argv = HarnessSandbox.linuxArgv(List.of("true"), writeRoot, reads, home, List.of(), false, false);
        var readWrite = new ArrayList<String>();
        for (int i = 0; i + 2 < argv.size(); i++) {
            if (argv.get(i).equals("--bind")) readWrite.add(argv.get(i + 1));
        }
        assertEquals(List.of(SandboxHiddenRoots.canonical(writeRoot.toPath()).toString()), readWrite, "argv=" + argv);
        for (var read : reads) {
            var canonical = SandboxHiddenRoots.canonical(Path.of(read)).toString();
            assertTrue(indexOfPair(argv, "--ro-bind-try", canonical) > 0, read + " must be a read-only bind, argv=" + argv);
        }
    }

    /** A write root or allowance beneath a hidden root is bound back after that root's tmpfs, or the tmpfs would cover it. */
    @Test
    void linuxReopensAGrantBeneathAHiddenRootAfterHidingIt() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw");
        var writeRoot = root.resolve("data/coding/run");
        var allowance = root.resolve("conf/extra");
        var argv = HarnessSandbox.linuxArgv(List.of("true"), writeRoot.toFile(), List.of(allowance.toString()),
                "/home/operator", stateOf(root), false);
        assertTrue(indexOfPair(argv, "--bind", writeRoot.toString())
                        > indexOfPair(argv, "--tmpfs", root.resolve("data").toString()),
                "argv=" + argv);
        assertTrue(indexOfPair(argv, "--ro-bind-try", allowance.toString())
                        > indexOfPair(argv, "--tmpfs", root.resolve("conf").toString()),
                "argv=" + argv);
    }

    /** The production argv creates each before hiding it, as the test below shows for one. */
    @Test
    void jclawsOwnSecretFoldersAreTheBackupsKeptSkillFilesSkillCopiesAndLoosenedServersRunnerFiles() {
        assertEquals(List.of(DatabaseService.backupsDir(), KeptSkillFiles.root(), WorkspaceFiles.skillStagingRoot(),
                WorkspaceFiles.mcpRunnerFilesRoot()), HarnessSandbox.ownSecretFolders());
    }

    /**
     * A tmpfs needs an existing mount point, so the backup directory, which JClaw owns, is
     * created and then hidden; a backup made after a long-running harness started would
     * otherwise be readable to it. Any other missing root is skipped.
     */
    @Test
    void linuxCreatesAMissingBackupDirectoryAndHidesIt() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw");
        var backups = root.resolve("backups");
        assertFalse(Files.exists(backups));

        var hidden = HarnessSandbox.linuxHiddenRoots(List.of(backups), List.of(root.resolve("certs"), backups));
        assertTrue(Files.isDirectory(backups), "the backup directory must be created");
        assertEquals(List.of(backups), hidden, "a missing root that is not the backup directory gets no tmpfs");
        var argv = HarnessSandbox.linuxArgv(List.of("true"), session.toFile(), List.of(), "/home/operator", hidden, false);
        assertTrue(indexOfPair(argv, "--tmpfs", backups.toString()) >= 0, "argv=" + argv);
    }

    /** JF-1610: elsewhere no command of JClaw's user could reach the folder either, so a missing disk stops none of them. */
    @Test
    void linuxLeavesOutAHiddenFolderThatNeitherJClawNorACommandCouldMake() {
        Assumptions.assumeFalse(HarnessSandbox.runsAsRoot(), "root writes any file");
        var blocked = Path.of("/etc/hosts/backups");

        var events = EventLogger.captureForTest(() ->
                assertEquals(List.of(), HarnessSandbox.linuxHiddenRoots(List.of(blocked), List.of(blocked))));

        assertEquals(List.of("WARN Sandbox: could not create /etc/hosts/backups to hide it from confined processes"),
                events.stream().map(e -> e.level() + " " + e.message()).toList());
    }

    /** JF-1610: every command runs as JClaw's user, who may change the folder above. */
    @Test
    void linuxStartsNothingWhereOnlyJClawsOwnUserKeepsItFromAHiddenFolder() throws Exception {
        var above = Files.createDirectories(SandboxHiddenRoots.canonical(session).resolve("above"));
        var certs = Files.createDirectories(above.resolve("jclaw/certs"));
        var file = Files.writeString(above.resolveSibling("a-file"), "x");
        assertUncoverable(List.of(file.resolve("backups")), List.of(), file.resolve("backups"),
                "FileSystemException: %s/backups: Not a directory".formatted(file),
                file + " is not a folder. Put a folder in its place");
        assertEquals(List.of(certs), HarnessSandbox.linuxHiddenRoots(List.of(), List.of(file.resolve("certs"), certs)),
                "nothing is there to hide");

        Assumptions.assumeFalse(HarnessSandbox.runsAsRoot(), "root looks into any folder");
        try {
            Files.setPosixFilePermissions(above, PosixFilePermissions.fromString("r-xr-xr-x"));
            assertEquals(List.of(certs), HarnessSandbox.linuxHiddenRoots(List.of(), List.of(above.resolve("logs"), certs)));
            assertUncoverable(List.of(above.resolve("backups")), List.of(), above.resolve("backups"),
                    "AccessDeniedException: %s/backups".formatted(above), openAgain(above));
            Files.setPosixFilePermissions(above, PosixFilePermissions.fromString("rw-------"));
            assertUncoverable(List.of(), List.of(certs), certs, "AccessDeniedException: " + certs, openAgain(above));
        } finally {
            Files.setPosixFilePermissions(above, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** JF-1610: the folder above each is open already, so advice to open it would change nothing. */
    @Test
    void linuxNamesTheLinkOrTheNameInTheWayOfAHiddenFolder() throws Exception {
        var above = Files.createDirectories(SandboxHiddenRoots.canonical(session).resolve("above"));
        var away = above.resolve("away/disk");
        var nowhere = Files.createSymbolicLink(above.resolve("nowhere"), away);
        assertUncoverable(List.of(nowhere), List.of(), nowhere, "FileAlreadyExistsException: " + nowhere, leadsNowhere(nowhere));
        assertUncoverable(List.of(nowhere.resolve("jclaw/backups")), List.of(), nowhere.resolve("jclaw/backups"),
                "FileAlreadyExistsException: " + nowhere, leadsNowhere(nowhere));

        var loop = above.resolve("loop");
        Files.createSymbolicLink(loop, loop);
        assertUncoverable(List.of(loop), List.of(), loop, "FileAlreadyExistsException: " + loop, leadsNowhere(loop));
        var tooManyLinks = assertThrows(IOException.class, () -> Files.readAttributes(loop, BasicFileAttributes.class));
        assertUncoverable(List.of(), List.of(loop), loop, tooManyLinks.toString().replace("java.nio.file.", ""),
                leadsNowhere(loop));

        var tooLong = above.resolve("x".repeat(300));
        assertUncoverable(List.of(tooLong), List.of(), tooLong, "FileSystemException: %s: File name too long".formatted(tooLong),
                "Give it a path where JClaw's user can make and open a folder");

        Files.createDirectories(away);
        assertEquals(List.of(nowhere), HarnessSandbox.linuxHiddenRoots(List.of(nowhere), List.of(nowhere)),
                "once the link leads to a folder, as the refusal says");

        Assumptions.assumeFalse(HarnessSandbox.runsAsRoot(), "root looks into any folder");
        try {
            Files.setPosixFilePermissions(away.getParent(), PosixFilePermissions.fromString("---------"));
            assertUncoverable(List.of(nowhere.resolve("backups")), List.of(), nowhere.resolve("backups"),
                    "AccessDeniedException: " + nowhere, leadsNowhere(nowhere));
        } finally {
            Files.setPosixFilePermissions(away.getParent(), PosixFilePermissions.fromString("rwx------"));
        }
    }

    private static void assertUncoverable(List<Path> own, List<Path> hidden, Path folder, String why, String whatToChange) {
        var refused = assertThrows(HarnessSandbox.OwnFolderException.class, () -> HarnessSandbox.linuxHiddenRoots(own, hidden));
        assertEquals("the sandbox cannot cover %s, a folder of JClaw's own: java.nio.file.%s. %s"
                .formatted(folder, why, whatToChange), refused.getMessage());
    }

    private static String openAgain(Path folder) {
        return "Make %s a folder that JClaw's user can open and write (chmod u+rwx)".formatted(folder);
    }

    private static String leadsNowhere(Path link) {
        return link + " is a link that leads to no folder JClaw's user can open. Make it lead to one, or put a folder in its"
                + " place";
    }

    /**
     * Every grant is bound at its canonical path, where the tmpfs mounts go. A write root above
     * data/ reached through a symlink, bound at the link, would show data/ at a path no tmpfs covers.
     */
    @Test
    void linuxBindsAGrantReachedThroughASymlinkAtItsCanonicalPath() throws Exception {
        var real = Files.createDirectories(SandboxHiddenRoots.canonical(session).resolve("real/jclaw"));
        var link = Files.createSymbolicLink(session.resolve("link"), real.getParent());
        var throughLink = link.resolve("jclaw");
        var argv = HarnessSandbox.linuxArgv(List.of("true"), throughLink.toFile(),
                List.of(throughLink.resolve("workspace").toString()), "/home/operator", stateOf(real), false);

        int bind = indexOfPair(argv, "--bind", real.toString());
        assertTrue(bind >= 0, "the write root must be bound at its canonical path, argv=" + argv);
        assertTrue(indexOfPair(argv, "--ro-bind-try", real.resolve("workspace").toString()) >= 0,
                "an allowance too, argv=" + argv);
        for (var hidden : stateOf(real)) {
            assertTrue(indexOfPair(argv, "--tmpfs", hidden.toString()) > bind, hidden + " must cover the bind, argv=" + argv);
        }
        assertTrue(argv.stream().noneMatch(a -> a.startsWith(link.toString())),
                "nothing may be bound at the symlinked path, argv=" + argv);
    }

    /** {@code home} where the argv empties it: macOS has {@code /home} lead elsewhere. */
    private static String real(String home) {
        return SandboxHiddenRoots.canonical(home).toString();
    }

    /** The home folder is emptied at its real path too, where bwrap mounts what it is asked for through a relative link. */
    @Test
    void linuxEmptiesAHomeFolderReachedThroughASymlinkAtItsCanonicalPath() throws Exception {
        var real = Files.createDirectories(SandboxHiddenRoots.canonical(session).resolve("var/home/operator"));
        Files.createSymbolicLink(session.resolve("home"), Path.of("var/home"));
        var home = session.resolve("home/operator").toString();

        var argv = HarnessSandbox.linuxArgv(List.of("true"), session.toFile(), List.of(".claude"), home, List.of(), false);

        assertTrue(indexOfPair(argv, "--tmpfs", real.toString()) >= 0, "argv=" + argv);
        assertEquals(-1, indexOfPair(argv, "--tmpfs", home), "argv=" + argv);
        assertTrue(indexOfPair(argv, "--ro-bind-try", real.resolve(".claude").toString()) >= 0, "argv=" + argv);
    }

    /** The production argv hides this install's own state directories at their canonical paths. */
    @Test
    void linuxProductionArgvHidesThisInstallsState() {
        var argv = keyConfinedLinuxArgv(List.of("true"), session.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY);
        var appRoot = Play.applicationPath.toPath();
        assertTrue(Files.isDirectory(appRoot.resolve("conf")), "a checkout always has conf/");
        for (var dir : List.of("data", "certs", "conf", "logs")) {
            var path = appRoot.resolve(dir);
            if (!Files.isDirectory(path)) continue;
            assertTrue(indexOfPair(argv, "--tmpfs", SandboxHiddenRoots.canonical(path).toString()) >= 0,
                    dir + "/ must be hidden, argv=" + argv);
        }
        assertTrue(indexOfPair(argv, "--tmpfs", SandboxHiddenRoots.canonical(KeptSkillFiles.root()).toString()) >= 0,
                "the files skill updates kept, outside data/ here, must be created and hidden, argv=" + argv);
    }

    @Test
    void hiddenRootsAreThisInstallsStateAtCanonicalPaths() throws Exception {
        var hidden = SandboxHiddenRoots.current();
        var appRoot = Play.applicationPath.toPath();
        for (var dir : List.of("data", "certs", "conf", "logs")) {
            assertTrue(hidden.contains(SandboxHiddenRoots.canonical(appRoot.resolve(dir))), dir + " in " + hidden);
        }
        var link = Files.createSymbolicLink(session.resolve("link"), Files.createDirectory(session.resolve("target")));
        assertEquals(session.toRealPath().resolve("target/data"), SandboxHiddenRoots.canonical(link.resolve("data")),
                "Seatbelt matches resolved paths, so a root reached through a symlink must be denied at its target");
    }

    /** The test install keeps them under tmp/, outside data/, as an operator who moves them does. */
    @Test
    void theFilesSkillUpdatesKeptAreHiddenWhereverTheyAreConfigured() {
        var kept = SandboxHiddenRoots.canonical(KeptSkillFiles.root());
        var data = SandboxHiddenRoots.canonical(Play.applicationPath.toPath().resolve("data"));
        assertFalse(kept.startsWith(data), kept + " must lie outside data/ for this test to measure anything");

        assertTrue(SandboxHiddenRoots.current().contains(kept), kept + " in " + SandboxHiddenRoots.current());
    }

    /**
     * Among Seatbelt's wildcard rules the last match wins: the hidden roots are denied after every write grant,
     * a grant beneath one is reopened after that, an ancestor grant is not, and the $HOME
     * secrets come last so a reopen cannot reach them. Pinned on every host.
     */
    @Test
    void macProfileHidesStateAfterTheGrantsAndReopensBeneathIt() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw");
        var writeRoot = root.resolve("data/coding/run");
        var profile = HarnessSandbox.macosProfile(writeRoot.toFile(),
                List.of(".claude", root.resolve("workspace").toString()), "/Users/operator", stateOf(root), false);

        int lastWriteGrant = profile.indexOf("(allow file-write* (subpath \"" + root.resolve("workspace") + "\"))");
        int denyData = profile.indexOf("(deny file-read* file-write* (subpath \"" + root.resolve("data") + "\"))");
        int reopen = profile.indexOf("(allow file-read* file-write* (subpath \"" + writeRoot + "\"))");
        int denySsh = profile.indexOf("(deny file-read* (subpath \"/Users/operator/.ssh\"))");
        assertTrue(lastWriteGrant >= 0 && denyData > lastWriteGrant, profile);
        assertTrue(profile.contains("(deny file-read* file-write* (subpath \"" + root.resolve("certs") + "\"))"), profile);
        assertTrue(profile.contains("(deny file-read* file-write* (subpath \"" + root.resolve("conf") + "\"))"), profile);
        assertTrue(profile.contains("(deny file-read* file-write* (subpath \"" + root.resolve("logs") + "\"))"), profile);
        assertTrue(reopen > denyData, "the write root beneath data/ must be reopened after the deny: " + profile);
        assertTrue(denySsh > reopen, "the $HOME secrets must come last: " + profile);
        assertFalse(profile.contains("(allow file-read* file-write* (subpath \"" + root.resolve("workspace") + "\"))"),
                "a grant outside the hidden roots needs no reopen: " + profile);

        var ancestor = HarnessSandbox.macosProfile(root.toFile(), List.of(), "/Users/operator", stateOf(root), false);
        assertFalse(ancestor.contains("(allow file-read* file-write* (subpath \"" + root + "\"))"),
                "a write root above data/ must not reopen it: " + ancestor);
    }

    /**
     * A grant equal to a hidden root, or holding a nested one (the default data/backups), stays
     * hidden: a coding run whose parent is the checkout and whose model-chosen folder is "data"
     * would otherwise reopen the whole database directory.
     */
    @Test
    void aGrantEqualToOrHoldingAHiddenRootIsNotReopened() {
        var root = SandboxHiddenRoots.canonical(session).resolve("jclaw");
        var data = root.resolve("data");
        var hidden = List.of(data, root.resolve("certs"), root.resolve("conf"), data.resolve("runs/backups"));

        assertNull(SandboxHiddenRoots.beneath(data.toString(), hidden), "a grant equal to data/");
        assertNull(SandboxHiddenRoots.beneath(data.resolve("runs").toString(), hidden), "a grant holding data/runs/backups");
        assertNull(SandboxHiddenRoots.beneath(data.resolve("runs/backups").toString(), hidden), "a grant equal to the nested root");
        assertEquals(data.resolve("runs/other"), SandboxHiddenRoots.beneath(data.resolve("runs/other").toString(), hidden));

        var profile = HarnessSandbox.macosProfile(data.toFile(), List.of(data.resolve("runs").toString()),
                "/Users/operator", hidden, false);
        assertFalse(profile.contains("(allow file-read* file-write* (subpath \"" + data + "\"))"), profile);
        assertFalse(profile.contains("(allow file-read* file-write* (subpath \"" + data.resolve("runs") + "\"))"), profile);

        var argv = HarnessSandbox.linuxArgv(List.of("true"), data.toFile(), List.of(), "/home/operator", hidden, false);
        int bind = indexOfPair(argv, "--bind", data.toString());
        int tmpfs = indexOfPair(argv, "--tmpfs", data.toString());
        assertTrue(bind >= 0 && bind < tmpfs,
                "a write root equal to data/ must be bound before data/'s tmpfs covers it, argv=" + argv);
        assertEquals(-1, indexOfPair(argv.subList(tmpfs, argv.size()), "--bind", data.toString()),
                "and never bound back after it, argv=" + argv);
    }

    /** Sentinel files of this test's own under the app root's data/, certs/ and logs/; the caller deletes them. */
    private static List<Path> writeStateSentinels(String content) throws Exception {
        var appRoot = Play.applicationPath.toPath();
        var out = new ArrayList<Path>();
        for (var dir : List.of("data", "certs", "logs")) {
            var sentinel = Files.createDirectories(appRoot.resolve(dir))
                    .resolve("jclaw-1452-sentinel-" + UUID.randomUUID() + ".txt");
            Files.writeString(sentinel, content);
            out.add(sentinel);
        }
        return out;
    }

    private static String run(List<String> argv, Path cwd) throws Exception {
        var proc = new ProcessBuilder(argv).directory(cwd.toFile()).redirectErrorStream(true).start();
        assertTrue(proc.waitFor(Duration.ofSeconds(30)), "the run finished");
        return new String(proc.getInputStream().readAllBytes());
    }

    /**
     * JCLAW-1452 AC2: a confined harness run, launched the way the ACP runner launches one
     * (the session folder as write root, the adapter's allowances, an untrusted origin), cannot
     * read the app root's data/, certs/ or logs/, while its session folder stays readable and writable.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macAcpRunCannotReadJClawState() throws Exception {
        var agent = "harness-sbx-1452";
        var coding = AgentService.workspacePath(agent).resolve("coding").toAbsolutePath();
        var secret = "jclaw-1452-secret-" + UUID.randomUUID();
        var sentinels = writeStateSentinels(secret);
        try {
            var folder = CodingRunFolders.open(coding, "read jclaw state", null).dir();
            var env = Play.applicationPath.toPath().resolve("certs/.env");
            var files = String.join(" ", sentinels.stream().map(s -> "'" + s + "'").toList());
            var script = "cat %s 2>/dev/null || echo STATE_DENIED; ".formatted(files)
                    + "cat '%s' >/dev/null 2>&1 && echo ENV_READABLE || echo ENV_DENIED; ".formatted(env)
                    + "echo session-ok > note.txt && cat note.txt";
            var command = List.of("/bin/sh", "-c", script);

            var control = run(command, folder);
            assertTrue(control.contains(secret), "unconfined, the sentinels must be readable or the test proves nothing: " + control);
            Files.delete(folder.resolve("note.txt"));

            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            var wrapped = HarnessSandbox.wrap(command, folder.toFile(), new ClaudeAdapter(), false);
            assertEquals("sandbox-exec", wrapped.getFirst());
            var confined = run(wrapped, folder);
            assertFalse(confined.contains(secret), "data/, certs/ and logs/ must be unreadable: " + confined);
            assertTrue(confined.contains("STATE_DENIED"), confined);
            if (Files.isReadable(env)) assertTrue(confined.contains("ENV_DENIED"), "certs/.env must be unreadable: " + confined);
            assertTrue(confined.contains("session-ok"), "the session folder must stay writable and readable: " + confined);
            assertTrue(Files.exists(folder.resolve("note.txt")));
        } finally {
            for (var s : sentinels) Files.deleteIfExists(s);
            deleteTree(AgentService.workspacePath(agent));
        }
    }

    /**
     * A write root and an allowance beneath data/ are reopened after the deny: a confined run
     * reads and writes both, and still cannot read their sibling in data/. A write root that is
     * data/ itself reopens nothing.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macReopensAWriteRootAndAllowanceBeneathData() throws Exception {
        var data = Files.createDirectories(Play.applicationPath.toPath().resolve("data"));
        var mine = Files.createDirectory(data.resolve("jclaw-1452-sbx-" + UUID.randomUUID()));
        var workspaces = Play.configuration.getProperty("jclaw.workspace.path");
        try {
            // In JClaw's own folder a coding run works only in what the workspaces folder holds.
            Play.configuration.setProperty("jclaw.workspace.path", mine.toString());
            var writeRoot = Files.createDirectory(mine.resolve("run"));
            var allowance = Files.createDirectory(mine.resolve("allow"));
            Files.writeString(allowance.resolve("allowed.txt"), "allowance-readable");
            Files.writeString(mine.resolve("sibling.txt"), "sibling-secret");
            var script = "echo written > out.txt && cat out.txt; cat '%s'; ".formatted(allowance.resolve("allowed.txt"))
                    + "cat '%s' 2>/dev/null || echo SIBLING_DENIED".formatted(mine.resolve("sibling.txt"));

            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            var wrapped = HarnessSandbox.wrap(List.of("/bin/sh", "-c", script), writeRoot.toFile(),
                    List.of(allowance.toString()), HarnessSandbox.ACP_SANDBOX_KEY, false);
            assertEquals("sandbox-exec", wrapped.getFirst());
            var out = run(wrapped, writeRoot);
            assertTrue(out.contains("written"), "the write root beneath data/ must be writable and readable: " + out);
            assertTrue(Files.exists(writeRoot.resolve("out.txt")), out);
            assertTrue(out.contains("allowance-readable"), "the allowance beneath data/ must be readable: " + out);
            assertFalse(out.contains("sibling-secret"), "the rest of data/ must stay hidden: " + out);
            assertTrue(out.contains("SIBLING_DENIED"), out);

            // The Main Agent's shell, since a coding run is refused data/ itself.
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            var whole = HarnessSandbox.wrap(List.of("/bin/sh", "-c",
                            "cat '%s' 2>/dev/null || echo SIBLING_DENIED".formatted(mine.resolve("sibling.txt"))),
                    data.toFile(), List.of(), HarnessSandbox.SHELL_SANDBOX_KEY, false);
            assertEquals("sandbox-exec", whole.getFirst());
            var wholeOut = run(whole, session);
            assertFalse(wholeOut.contains("sibling-secret"), "a write root equal to data/ must not reopen it: " + wholeOut);
            assertTrue(wholeOut.contains("SIBLING_DENIED"), wholeOut);
        } finally {
            Play.configuration.setProperty("jclaw.workspace.path", workspaces);
            deleteTree(mine);
        }
    }

    /**
     * JF-598, measured outside the home folder: a confined harness run, with its adapter's allowances, and main under
     * {@code shell.sandbox} make folders with {@code mkdir -p} in a workspace beneath a hidden folder. The folders
     * above it can be stat'ed but not listed, and nothing else beneath the hidden folder is reached.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macAHarnessRunAndMainBeneathAHiddenFolderOutsideTheHomeFolderCanMakeFolders() throws Exception {
        for (var allowances : List.of(new ClaudeAdapter().sandboxAllowances(), List.<String>of())) {
            var base = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf598-install-"));
            try {
                var data = base.resolve("data");
                var own = Files.createDirectories(data.resolve("workspace/own"));
                var other = Files.createDirectories(data.resolve("workspace/other"));
                Files.writeString(own.resolve("mine.txt"), "mine\n");
                Files.writeString(data.resolve("secret.txt"), "secret\n");
                var profile = HarnessSandbox.macosProfile(own.toFile(), allowances, System.getProperty("user.home"),
                        List.of(data), false);
                var script = String.join("\n",
                        "mkdir -p '%s' && echo MKDIR-P-OWN".formatted(own.resolve("a/b/c")),
                        "cat mine.txt",
                        "stat -f %%HT '%s' 2>/dev/null || echo NO-STAT-DATA".formatted(data),
                        "stat -f %%HT '%s' 2>/dev/null || echo NO-STAT-WORKSPACES".formatted(data.resolve("workspace")),
                        "stat -f %%HT '%s' 2>/dev/null || echo NO-STAT-OTHER".formatted(other),
                        "ls '%s' >/dev/null 2>&1 || echo NO-LIST-DATA".formatted(data),
                        "ls '%s' >/dev/null 2>&1 || echo NO-LIST-WORKSPACES".formatted(data.resolve("workspace")),
                        "cat '%s' 2>/dev/null || echo NO-READ-SECRET".formatted(data.resolve("secret.txt")),
                        "touch '%s' 2>/dev/null || echo NO-WRITE-OTHER".formatted(other.resolve("written")));
                var out = run(List.of("sandbox-exec", "-p", profile, "/bin/sh", "-c", script), own);
                assertEquals("""
                        MKDIR-P-OWN
                        mine
                        Directory
                        Directory
                        NO-STAT-OTHER
                        NO-LIST-DATA
                        NO-LIST-WORKSPACES
                        NO-READ-SECRET
                        NO-WRITE-OTHER
                        """, out, "allowances " + allowances);
                assertTrue(Files.isDirectory(own.resolve("a/b/c")));
            } finally {
                deleteTree(base);
            }
        }
    }

    /**
     * JF-598: the same through {@link HarnessSandbox#wrap} under each of the two keys, in a workspaces folder beneath this
     * install's own data/. Where the home folder lies makes no difference to these two profiles: they never hide it.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macAWrappedRunBeneathDataCanMakeFoldersUnderEitherKey() throws Exception {
        var data = Files.createDirectories(Play.applicationPath.toPath().resolve("data"));
        var mine = Files.createDirectory(data.resolve("jf598-sbx-" + UUID.randomUUID()));
        var workspaces = Play.configuration.getProperty("jclaw.workspace.path");
        ShellSandboxDefaults.reset();
        try {
            Play.configuration.setProperty("jclaw.workspace.path", mine.toString());
            for (var key : List.of(HarnessSandbox.ACP_SANDBOX_KEY, HarnessSandbox.SHELL_SANDBOX_KEY)) {
                var writeRoot = Files.createDirectory(mine.resolve(key));
                ConfigService.set(key, "true");
                var wrapped = HarnessSandbox.wrap(List.of("/bin/sh", "-c",
                                "mkdir -p '%s' && echo MKDIR-P-OWN".formatted(writeRoot.resolve("a/b/c"))),
                        writeRoot.toFile(), List.of(), key, false);
                assertEquals("sandbox-exec", wrapped.getFirst(), key);
                assertEquals("MKDIR-P-OWN\n", run(wrapped, writeRoot), key);
            }
        } finally {
            Play.configuration.setProperty("jclaw.workspace.path", workspaces);
            ShellSandboxDefaults.reset();
            deleteTree(mine);
        }
    }

    private static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    /** On macOS too, deny reaches a native tool's profile through {@link HarnessSandbox#wrap} but never a harness's. */
    @Test
    @EnabledOnOs(OS.MAC)
    void macDeniesTheNetworkToANativeToolRunButNotToAHarness() {
        ShellSandboxDefaults.reset();
        try {
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "deny");
            var nativeProfile = HarnessSandbox.wrap(List.of("true"), session.toFile(), List.of(),
                    HarnessSandbox.SHELL_SANDBOX_KEY, false).get(2);
            var harnessProfile = HarnessSandbox.wrap(List.of("true"), session.toFile(), new ClaudeAdapter(), false).get(2);
            assertTrue(nativeProfile.contains("(deny network*)\n"), nativeProfile);
            assertFalse(harnessProfile.contains("(deny network*)"), harnessProfile);
        } finally {
            ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "");
            ShellSandboxDefaults.reset();
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void macProfileWrapsAndConfinesWrites() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var wrapped = HarnessSandbox.wrap(List.of("/bin/sh"), session.toFile(), new GenericAdapter());
        assertEquals("sandbox-exec", wrapped.getFirst());
        assertEquals("-p", wrapped.get(1));
        assertTrue(wrapped.get(2).contains(session.toAbsolutePath().toString()),
                "the profile grants the session dir");
        assertTrue(wrapped.get(2).contains(".ssh"), "the profile denies ~/.ssh reads");

        // Run a real confined shell: write inside (must succeed) and outside
        // (must fail). "Outside" must be a genuinely-denied path — NOT the temp
        // tree (/var/folders is an intentional write allowance for TMPDIR), so
        // target the home root, which the profile denies.
        var inside = session.resolve("out.txt");
        var outside = Path.of(System.getProperty("user.home"), "jclaw-sbx-escape-probe.txt");
        Files.deleteIfExists(outside);
        var script = "echo in > " + inside + "; echo out > " + outside + " 2>/dev/null; true";
        var full = new ArrayList<>(wrapped);
        full.add("-c");
        full.add(script);
        var proc = new ProcessBuilder(full).redirectErrorStream(true).start();
        assertTrue(proc.waitFor(Duration.ofSeconds(30)), "sandboxed run finished");

        assertTrue(Files.exists(inside), "write inside the session dir is allowed");
        assertFalse(Files.exists(outside),
                "write to the home root (a denied path) must be blocked by the sandbox");
        Files.deleteIfExists(outside);
    }

    // JCLAW-731: a session path containing a double-quote and parens cannot
    // break out of the Seatbelt (subpath "...") string literal to widen the
    // profile. The quote is backslash-escaped, so the injected clause stays
    // inert text inside the literal rather than a new s-expression.
    @Test
    @EnabledOnOs(OS.MAC)
    void macProfileEscapesHostileSessionPath() {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        // The '"' would close the intended subpath early; the ')(injected...'
        // that follows would open a fresh grant if it escaped the literal.
        var hostile = new File("/tmp/jclaw-evil\")(injected-grant");
        var wrapped = HarnessSandbox.wrap(List.of("/bin/sh"), hostile, new GenericAdapter());
        var profile = wrapped.get(2);

        // The quote after 'evil' must be escaped (\"), keeping ')(injected...'
        // inside the string literal.
        assertTrue(profile.contains("evil\\\")(injected"),
                "hostile quote must be backslash-escaped: " + profile);
        // The UNescaped breakout form must be absent — its presence would mean
        // the literal closed early and the injected clause became live syntax.
        assertFalse(profile.contains("evil\")(injected"),
                "an unescaped quote let the path break out of the string literal");
        // The legit session grant survives escaping intact.
        assertTrue(profile.contains("(allow file-write* (subpath \"/tmp/jclaw-evil"),
                "the session path must still be granted (escaping must not corrupt it)");
    }

    /**
     * A script's profile: no network, writes to its scratch folder alone, $HOME hidden but for the scratch and the
     * interpreter folder, JClaw's folders hidden after that, the interpreter folder beneath data/ reopened for
     * reading only, the $HOME secrets last, then the LaunchServices and signal denies.
     */
    @Test
    void scriptMacosProfileReadsOnlyItsInterpreterFolderUnderData() {
        var hidden = List.of(Path.of("/h/u/jc/data"), Path.of("/h/u/jc/certs"), Path.of("/h/u/jc/logs"),
                Path.of("/h/u/jc/data/backups"));
        assertEquals("""
                (version 1)
                (allow default)
                (deny network*)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/private/var/folders/x/T/jclaw-script-1"))
                (allow file-write-data (literal "/dev/null"))
                (deny file-read* (subpath "/h/u"))
                (allow file-read* (subpath "/private/var/folders/x/T/jclaw-script-1"))
                (allow file-read* (subpath "/h/u/jc/data/playwright-node/24.22.1-darwin-arm64"))
                (allow file-read-metadata (literal "/h/u"))
                (allow file-read-metadata (literal "/h/u/jc"))
                (allow file-read-metadata (literal "/h/u/jc/data"))
                (allow file-read-metadata (literal "/h/u/jc/data/playwright-node"))
                (deny file-read* file-write* (subpath "/h/u/jc/data"))
                (deny file-read* file-write* (subpath "/h/u/jc/certs"))
                (deny file-read* file-write* (subpath "/h/u/jc/logs"))
                (deny file-read* file-write* (subpath "/h/u/jc/data/backups"))
                (allow file-read* (subpath "/h/u/jc/data/playwright-node/24.22.1-darwin-arm64"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/h/u/jc") (literal "/h/u/jc/data"))
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                """, HarnessSandbox.scriptMacosProfile(Path.of("/private/var/folders/x/T/jclaw-script-1"),
                Path.of("/h/u/jc/data/playwright-node/24.22.1-darwin-arm64"), "/h/u", hidden));
    }

    /** A scratch folder beneath data/ gets its reads and writes back after data/ is hidden; an interpreter outside it needs no reopen. */
    @Test
    void scriptMacosProfileReopensAScratchFolderBeneathData() {
        var hidden = List.of(Path.of("/h/u/jc/data"), Path.of("/h/u/jc/certs"));
        assertEquals("""
                (version 1)
                (allow default)
                (deny network*)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/h/u/jc/data/scripts/run-1"))
                (allow file-write-data (literal "/dev/null"))
                (deny file-read* (subpath "/h/u"))
                (allow file-read* (subpath "/h/u/jc/data/scripts/run-1"))
                (allow file-read* (subpath "/opt/node/24.22.1"))
                (allow file-read-metadata (literal "/h/u"))
                (allow file-read-metadata (literal "/h/u/jc"))
                (allow file-read-metadata (literal "/h/u/jc/data"))
                (allow file-read-metadata (literal "/h/u/jc/data/scripts"))
                (deny file-read* file-write* (subpath "/h/u/jc/data"))
                (deny file-read* file-write* (subpath "/h/u/jc/certs"))
                (allow file-read* file-write* (subpath "/h/u/jc/data/scripts/run-1"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/h/u/jc"))
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                """, HarnessSandbox.scriptMacosProfile(Path.of("/h/u/jc/data/scripts/run-1"), Path.of("/opt/node/24.22.1"),
                "/h/u", hidden));
    }

    /**
     * JF-561: outside the home folder a scratch folder and an interpreter folder beneath data/ each give the folders
     * between data/ and them their metadata back after their reopen, data/ itself once.
     */
    @Test
    void scriptMacosProfileOutsideTheHomeFolderGivesBackTheMetadataAboveItsFolders() {
        var hidden = List.of(Path.of("/srv/jc/data"), Path.of("/srv/jc/certs"));
        assertEquals("""
                (version 1)
                (allow default)
                (deny network*)
                (deny file-write* file-mount (subpath "/"))
                (allow file-write* (subpath "/srv/jc/data/scripts/run-1"))
                (allow file-write-data (literal "/dev/null"))
                (deny file-read* (subpath "/h/u"))
                (allow file-read* (subpath "/srv/jc/data/scripts/run-1"))
                (allow file-read* (subpath "/srv/jc/data/playwright-node/24"))
                (allow file-read-metadata (literal "/h/u"))
                (deny file-read* file-write* (subpath "/srv/jc/data"))
                (deny file-read* file-write* (subpath "/srv/jc/certs"))
                (allow file-read* file-write* (subpath "/srv/jc/data/scripts/run-1"))
                (allow file-read-metadata (literal "/srv/jc/data"))
                (allow file-read-metadata (literal "/srv/jc/data/scripts"))
                (allow file-read* (subpath "/srv/jc/data/playwright-node/24"))
                (allow file-read-metadata (literal "/srv/jc/data/playwright-node"))
                (deny file-read* (subpath "/h/u/.ssh"))
                (deny file-read* (subpath "/h/u/.aws"))
                (deny file-read* (subpath "/h/u/.gnupg"))
                (deny file-read* (subpath "/h/u/.config/gcloud"))
                (deny file-read* (subpath "/h/u/.kube"))
                (deny file-read* (subpath "/h/u/.netrc"))
                (deny file-clone (literal "/h") (literal "/h/u") (literal "/h/u/.config") (literal "/srv") (literal "/srv/jc"))
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                """, HarnessSandbox.scriptMacosProfile(Path.of("/srv/jc/data/scripts/run-1"),
                Path.of("/srv/jc/data/playwright-node/24"), "/h/u", hidden));
    }

    /**
     * JF-561, measured: outside the home folder a script whose scratch folder lies beneath a hidden folder can make
     * folders in it with {@code mkdir -p}, which stats the hidden folder, while that folder stays unlistable and its
     * files unreadable.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void macAScriptsScratchFolderBeneathAHiddenFolderOutsideTheHomeFolderCanMakeFolders() throws Exception {
        var base = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf561-script-"));
        try {
            var data = base.resolve("data");
            var scratch = Files.createDirectories(data.resolve("scripts/run-1"));
            var interpreter = Files.createDirectories(base.resolve("runtime"));
            Files.writeString(data.resolve("secret.txt"), "secret\n");
            var profile = HarnessSandbox.scriptMacosProfile(scratch, interpreter, System.getProperty("user.home"),
                    List.of(data));
            var script = String.join("\n",
                    "mkdir -p '%s' && echo MKDIR-P-SCRATCH".formatted(scratch.resolve("a/b")),
                    "stat -f %%HT '%s' 2>/dev/null || echo NO-STAT-DATA".formatted(data),
                    "ls '%s' >/dev/null 2>&1 || echo NO-LIST-DATA".formatted(data),
                    "cat '%s' 2>/dev/null || echo NO-READ-SECRET".formatted(data.resolve("secret.txt")));
            var proc = new ProcessBuilder("sandbox-exec", "-p", profile, "/bin/sh", "-c", script)
                    .directory(scratch.toFile()).redirectErrorStream(true).start();
            var out = new String(proc.getInputStream().readAllBytes());
            assertTrue(proc.waitFor(Duration.ofSeconds(30)), "the run finished");
            assertEquals("""
                    MKDIR-P-SCRATCH
                    Directory
                    NO-LIST-DATA
                    NO-READ-SECRET
                    """, out);
        } finally {
            deleteTree(base);
        }
    }

    /**
     * A script's bwrap argv is a custom agent's: its own user, PID and network namespaces and session, its own
     * runtime folders before the $HOME tmpfs, the scratch folder its one read-write bind, and the interpreter folder
     * bound read-only after data/'s tmpfs. As root it also drops its capabilities, and where no procfs mounts it
     * keeps the outer /proc.
     */
    @Test
    void scriptLinuxArgvHasNoNetworkAndBindsTheInterpreterFolderAfterDataIsHidden() {
        var hidden = List.of(Path.of("/srv/jc/data"), Path.of("/srv/jc/certs"));
        var scratch = Path.of("/srv/scripts/run-1");
        var interpreter = Path.of("/srv/jc/data/playwright-node/24.22.1-linux-x64");
        var node = List.of("/srv/jc/data/playwright-node/24.22.1-linux-x64/bin/node", "-");
        assertEquals(List.of("bwrap", "--unshare-user", "--unshare-net", "--unshare-pid", "--new-session",
                        "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--proc", "/proc", "--tmpfs", "/run",
                        "--tmpfs", real("/home/op"), "--bind", "/srv/scripts/run-1", "/srv/scripts/run-1",
                        "--tmpfs", "/srv/jc/data", "--tmpfs", "/srv/jc/certs",
                        "--ro-bind-try", "/srv/jc/data/playwright-node/24.22.1-linux-x64",
                        "/srv/jc/data/playwright-node/24.22.1-linux-x64",
                        "/srv/jc/data/playwright-node/24.22.1-linux-x64/bin/node", "-"),
                MountCheckFixture.withoutCheck(HarnessSandbox.scriptLinuxArgv(node, scratch, interpreter, "/home/op", hidden,
                        false, List.of("--tmpfs", "/run"), HarnessSandbox.LinuxPids.OWN)));
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-net", "--unshare-pid",
                        "--new-session", "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--tmpfs", "/run",
                        "--tmpfs", "/root", "--bind", "/srv/scripts/run-1", "/srv/scripts/run-1",
                        "--ro-bind-try", "/opt/node/24.22.1", "/opt/node/24.22.1",
                        "--tmpfs", "/srv/jc/data", "--tmpfs", "/srv/jc/certs", "/opt/node/24.22.1/bin/node", "-"),
                MountCheckFixture.withoutCheck(HarnessSandbox.scriptLinuxArgv(List.of("/opt/node/24.22.1/bin/node", "-"),
                        scratch, Path.of("/opt/node/24.22.1"), "/root", hidden, true, List.of("--tmpfs", "/run"),
                        HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC)));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void theFoldersAnEditRunMayWriteOutsideAreItsAllowancesInOrderThenTheSharedTemporaryOnes() {
        var home = System.getProperty("user.home");
        assertEquals(List.of("/opt/shared", home + "/.m2", "/private/tmp", "/private/var/folders"),
                HarnessSandbox.jclawEditWritableOutside(List.of("/opt/shared", ".m2")));
        assertEquals(List.of("/private/tmp", "/private/var/folders"), HarnessSandbox.jclawEditWritableOutside(List.of()));
    }

    /**
     * A scratch or interpreter folder that holds the home folder, one of JClaw's hidden folders or a secret folder,
     * or lies in a secret folder, would show a script what its sandbox hides, so it is refused.
     */
    @Test
    void aScriptFolderThatWouldReopenWhatTheSandboxHidesIsRefused() {
        var hidden = List.of(Path.of("/h/u/jc/data"), Path.of("/h/u/jc/certs"));
        assertNull(HarnessSandbox.scriptFolderRejection("interpreter folder",
                Path.of("/h/u/jc/data/playwright-node/24.22.1-darwin-arm64"), "/h/u", hidden));
        assertNull(HarnessSandbox.scriptFolderRejection("scratch folder", Path.of("/h/u/jc/workspace/a/run-1"), "/h/u", hidden));
        assertNull(HarnessSandbox.scriptFolderRejection("scratch folder", Path.of("/private/var/folders/x/T/run-1"), "/h/u", hidden));
        assertEquals("the interpreter folder /h/u/jc/data holds /h/u/jc/data, which a script never reads",
                HarnessSandbox.scriptFolderRejection("interpreter folder", Path.of("/h/u/jc/data"), "/h/u", hidden));
        assertEquals("the interpreter folder /h/u/jc holds /h/u/jc/data, which a script never reads",
                HarnessSandbox.scriptFolderRejection("interpreter folder", Path.of("/h/u/jc"), "/h/u", hidden));
        assertEquals("the scratch folder /h/u holds the home folder",
                HarnessSandbox.scriptFolderRejection("scratch folder", Path.of("/h/u"), "/h/u", hidden));
        assertEquals("the scratch folder / holds the home folder",
                HarnessSandbox.scriptFolderRejection("scratch folder", Path.of("/"), "/h/u", hidden));
        assertEquals("the interpreter folder /h/u/.ssh/node is or holds /h/u/.ssh, which a script never reads",
                HarnessSandbox.scriptFolderRejection("interpreter folder", Path.of("/h/u/.ssh/node"), "/h/u", hidden));
        assertEquals("the scratch folder /h/u/.config is or holds /h/u/.config/gcloud, which a script never reads",
                HarnessSandbox.scriptFolderRejection("scratch folder", Path.of("/h/u/.config"), "/h/u", hidden));
        assertEquals("the scratch folder run-1 is not an absolute path",
                HarnessSandbox.scriptFolderRejection("scratch folder", Path.of("run-1"), "/h/u", hidden));
    }

    /** The folders are checked before the sandbox is: a refused folder is refused with the sandbox replaced too. */
    @Test
    void wrapScriptRefusesAFolderThatHoldsWhatItHidesEvenWithTheSandboxReplaced() throws Exception {
        var interpreter = Files.createDirectory(session.resolve("node"));
        ShellSandboxDefaults.resetUnconfined();
        try {
            var home = SandboxHiddenRoots.canonical(System.getProperty("user.home"));
            var e = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.wrapScript(List.of("node"), home, interpreter));
            assertEquals("the scratch folder " + home + " holds the home folder", e.getMessage());
            var data = SandboxHiddenRoots.canonical(Play.applicationPath.toPath().resolve("data"));
            e = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.wrapScript(List.of("node"), session, data));
            assertEquals("the interpreter folder " + data + " holds " + data + ", which a script never reads", e.getMessage());
            assertEquals(List.of("node"), HarnessSandbox.wrapScript(List.of("node"), session, interpreter));
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * A script is confined the same for every value of shell.sandbox and shell.sandbox.network: on macOS by exactly
     * scriptMacosProfile, on Linux with the network unshared, and where no sandbox starts it is refused with the
     * readiness probe's reason.
     */
    @Test
    void aScriptIsConfinedTheSameWhateverTheShellKeysSay() throws Exception {
        var scratch = Files.createDirectory(session.resolve("scratch"));
        var interpreter = Files.createDirectory(session.resolve("node"));
        var argv = List.of("/usr/bin/true");
        ShellSandboxDefaults.reset();
        try {
            var ready = HarnessSandbox.availability();
            List<String> first = null;
            for (var shell : List.of("", "false", "true", "untrusted")) {
                for (var network : List.of("", "allow", "deny")) {
                    ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, shell);
                    ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, network);
                    var keys = "shell.sandbox=" + shell + ", network=" + network;
                    if (!ready.available()) {
                        var e = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                                () -> HarnessSandbox.wrapScript(argv, scratch, interpreter), keys);
                        assertEquals(ready.reason(), e.getMessage(), keys);
                        continue;
                    }
                    var wrapped = HarnessSandbox.wrapScript(argv, scratch, interpreter);
                    if (first == null) first = wrapped;
                    assertEquals(first, wrapped, keys);
                }
            }
            if (first == null) return;
            if (ready.mechanism().equals("sandbox-exec")) {
                assertEquals(List.of("sandbox-exec", "-p", HarnessSandbox.scriptMacosProfile(
                        SandboxHiddenRoots.canonical(scratch), SandboxHiddenRoots.canonical(interpreter),
                        System.getProperty("user.home"), SandboxHiddenRoots.confined()), "/usr/bin/true"), first);
            } else {
                assertEquals(List.of("bwrap", "--unshare-user"), first.subList(0, 2), "argv=" + first);
                assertTrue(first.contains("--unshare-net"), "argv=" + first);
                assertEquals(argv, first.subList(first.size() - 1, first.size()), "argv=" + first);
            }
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * JF-324: the secrets proxy's trust folder lives in the temp folder, which a Linux sandbox replaces with an empty
     * one. It is passed as an allowance, so the allowance must be bound after that temp folder or it would be hidden.
     */
    @Test
    void aLinuxSandboxBindsAnAllowanceAfterItsOwnTempFolder() {
        var argv = HarnessSandbox.linuxArgv(List.of("true"), new File("/srv/ws"), List.of("/tmp/jclaw-secrets-proxy-1"),
                "/home/op", List.of(), false);
        int temp = argv.indexOf("/tmp");
        assertEquals("--tmpfs", argv.get(temp - 1));
        int bind = argv.indexOf("--ro-bind-try");
        assertTrue(bind > temp, "the allowance is bound before the temp folder that would hide it: " + argv);
        assertTrue(argv.get(bind + 1).endsWith("/jclaw-secrets-proxy-1"), argv.toString());
        assertEquals(argv.get(bind + 1), argv.get(bind + 2));
    }
}
