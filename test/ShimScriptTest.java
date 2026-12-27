import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import java.io.File;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Runs the {@code jclaw} command {@code jclaw.sh shim} writes, from the deleted directory a shell is left in when an
 * upgrade replaces the install it sat in, with its {@code exec} pointed at a stub that prints the directory it started
 * in and its arguments.
 */
class ShimScriptTest extends UnitTest {

    private static final Path REPO = Path.of(Play.applicationPath.getAbsolutePath());

    @TempDir
    Path tmp;

    @Test
    void aShimStartedInADeletedDirectoryRunsJclawFromTheRoot() throws Exception {
        var run = shimFromADeletedDirectory();

        assertEquals("/\n", run.out(), () -> "stderr:\n" + run.err());
    }

    @Test
    void aShimStartedInADeletedDirectoryPrintsNoShellError() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/zsh")) || Files.isExecutable(Path.of("/usr/bin/zsh")),
                "without zsh the shim runs under /bin/sh, which prints the getcwd error before its first line");

        assertEquals("", shimFromADeletedDirectory().err());
    }

    @Test
    void aShimStartedInALiveDirectoryStaysThereAndPassesItsArgumentsIntact() throws Exception {
        var live = Files.createDirectory(tmp.resolve("live")).toRealPath();

        var run = shim("cd \"$1\" && shift && exec \"$@\"", live, "a b", "", "$HOME");

        assertEquals(live + "\n[a b]\n[]\n[$HOME]\n", run.out());
        assertEquals("", run.err());
    }

    @Test
    void theShimNamesTheInstallAsTheOperatorDoes() throws Exception {
        var root = tmp.toRealPath();
        var real = Files.createDirectory(root.resolve("real"));
        var link = Files.createSymbolicLink(root.resolve("link"), real);
        var second = Files.createSymbolicLink(root.resolve("second"), real);
        var other = Files.createDirectory(root.resolve("other"));
        Files.copy(REPO.resolve("jclaw.sh"), real.resolve("jclaw.sh"));

        assertEquals(link, shimTarget(link, null));
        assertEquals(real, shimTarget(real, null));
        assertEquals(link, shimTarget(real, link), "JClaw calls the script by the real folder, and passes the name on");
        assertEquals(real, shimTarget(real, other), "a name that leads elsewhere is not this install's");
        assertEquals(real, shimTarget(real, root.resolve("gone")));
        assertEquals(link, shimTarget(link, second), "the name the operator called it by comes first");
    }

    /** The jclaw command names the link, and JClaw calls the script by the real folder and passes that name on. */
    @Test
    void theScriptKnowsAJclawCommandThatNamesItsInstallByTheNameHandedOn() throws Exception {
        var root = tmp.toRealPath();
        var real = Files.createDirectory(root.resolve("real"));
        var link = Files.createSymbolicLink(root.resolve("link"), real);
        Files.copy(REPO.resolve("jclaw.sh"), real.resolve("jclaw.sh"));
        assertEquals(link, shimTarget(link, null));

        assertEquals("Usage: jclaw completion <bash|zsh|install|uninstall>", hint(real, link));
        assertEquals("Usage: ./jclaw.sh completion <bash|zsh|install|uninstall>", hint(real, null));
        assertEquals("free\n", shimIsFree(real, link));
        assertEquals("taken\n", shimIsFree(real, null), "that command is another install's for all the script knows");
    }

    /** A bundle's launcher gives the JVM the folder it is called in, so a link changed later is no part of what the JVM uses. */
    @Test
    void aBundleStartedThroughALinkCallsItsLauncherInTheRealFolderAndNamesTheLink() throws Exception {
        var root = tmp.toRealPath();
        var real = Files.createDirectories(root.resolve("real"));
        var link = Files.createSymbolicLink(root.resolve("the link"), real);
        Files.copy(REPO.resolve("jclaw.sh"), real.resolve("jclaw.sh"));
        Files.writeString(Files.createDirectory(real.resolve("certs")).resolve(".env"), "PLAY_SECRET=test\n");
        Files.writeString(Files.createDirectory(real.resolve("conf")).resolve("application.conf"),
                "application.secret=${PLAY_SECRET}\n");
        Files.createFile(Files.createDirectory(real.resolve("precompiled")).resolve("classes.jar"));
        Files.createDirectories(real.resolve("public/spa"));
        // The server it names has already exited, so the start ends at once instead of waiting for an answer.
        var launcher = Files.writeString(real.resolve("play"), """
                #!/bin/sh
                printf '%s\\n' "$0" "$@" > calls
                sh -c 'echo $$' > server.pid
                """);
        assertTrue(launcher.toFile().setExecutable(true));

        assertEquals(List.of("-Djclaw.install.path=" + link), startedBy(link, launcher));
        assertEquals(List.of(), startedBy(real, launcher), "no link, nothing to tell");
    }

    // --- helpers ---

    /** What {@code launcher} is told about the install's name when the script in {@code dir} starts it. */
    private List<String> startedBy(Path dir, Path launcher) throws Exception {
        int port;
        try (var free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        var start = new ProcessBuilder("/bin/bash", dir.resolve("jclaw.sh").toString(), "--backend-port", Integer.toString(port),
                "start").directory(tmp.toFile()).redirectErrorStream(true);
        start.environment().put("JCLAW_AOT", "off");
        start.environment().remove("JCLAW_INSTALL_PATH");
        start.environment().remove("PLAY_SECRET");
        var done = finish(start);
        assertEquals(1, done.exitCode, done.run.out());
        assertTrue(done.run.out().contains("Error: Play backend exited during startup (pid "), done.run.out());
        var called = Files.readAllLines(launcher.resolveSibling("calls"));
        assertEquals(List.of(launcher.toString(), "start"), called.subList(0, 2));
        return called.stream().filter(a -> a.contains("install.path")).toList();
    }

    /** The folder the shim runs jclaw.sh in, written by the script in {@code dir} with {@code handedOn} as the install's name. */
    private Path shimTarget(Path dir, @Nullable Path handedOn) throws Exception {
        var bin = Files.createDirectories(tmp.resolve("bin"));
        var write = new ProcessBuilder("/bin/bash", dir.resolve("jclaw.sh").toString(), "shim").directory(tmp.toFile())
                .redirectErrorStream(true);
        write.environment().put("JCLAW_BIN_DIR", bin.toString());
        handOn(write, handedOn);
        var done = finish(write);
        assertEquals(0, done.exitCode, done.run.out());
        var exec = Files.readAllLines(bin.resolve("jclaw")).getLast();
        assertTrue(exec.startsWith("exec \"") && exec.endsWith("/jclaw.sh\" \"$@\""), exec);
        return Path.of(exec.substring("exec \"".length(), exec.length() - "/jclaw.sh\" \"$@\"".length()));
    }

    /** The first line of a command's help from the script in {@code dir}, with {@link #shimTarget}'s command on the path. */
    private String hint(Path dir, @Nullable Path handedOn) throws Exception {
        return withTheShimOnThePath(dir.resolve("jclaw.sh"), handedOn, "completion", "--help").lines().findFirst().orElseThrow();
    }

    /** What {@code shim_is_free}, which an upgrade asks before it writes the command anew, says in the script in {@code dir}. */
    private String shimIsFree(Path dir, @Nullable Path handedOn) throws Exception {
        var script = Files.readString(REPO.resolve("jclaw.sh"));
        var name = Pattern.compile("(?ms)\\A.*?^export JCLAW_INSTALL_PATH=[^\\n]*\\n").matcher(script);
        assertTrue(name.find(), "jclaw.sh no longer exports JCLAW_INSTALL_PATH");
        var free = Pattern.compile("(?ms)^shim_is_free\\(\\) \\{\\n.*?^\\}\\n").matcher(script);
        assertTrue(free.find(), "jclaw.sh no longer defines shim_is_free");
        var asks = Files.writeString(dir.resolve("asks.sh"),
                name.group() + free.group() + "if shim_is_free; then echo free; else echo taken; fi\n");
        return withTheShimOnThePath(asks, handedOn);
    }

    private String withTheShimOnThePath(Path script, @Nullable Path handedOn, String... args) throws Exception {
        var command = new ArrayList<>(List.of("/bin/bash", script.toString()));
        command.addAll(List.of(args));
        var run = new ProcessBuilder(command).directory(tmp.toFile()).redirectErrorStream(true);
        run.environment().merge("PATH", tmp.resolve("bin").toString(), (path, bin) -> bin + File.pathSeparator + path);
        handOn(run, handedOn);
        var done = finish(run);
        assertEquals(0, done.exitCode, done.run.out());
        return done.run.out();
    }

    private static void handOn(ProcessBuilder script, @Nullable Path installName) {
        script.environment().remove("JCLAW_INSTALL_PATH");
        if (installName != null) script.environment().put("JCLAW_INSTALL_PATH", installName.toString());
    }

    private record Run(String out, String err) {}

    private Run shimFromADeletedDirectory() throws Exception {
        var gone = Files.createDirectory(tmp.resolve("gone"));
        return shim("cd \"$1\" && rmdir \"$PWD\" && shift && exec \"$@\"", gone);
    }

    /** Starts the shim through {@code launcher}, a bash script given the directory, the shim and the arguments. */
    private Run shim(String launcher, Path dir, String... args) throws Exception {
        var bin = Files.createDirectories(tmp.resolve("bin"));
        var write = new ProcessBuilder("/bin/bash", REPO.resolve("jclaw.sh").toString(), "shim")
                .directory(REPO.toFile()).redirectErrorStream(true);
        write.environment().put("JCLAW_BIN_DIR", bin.toString());
        assertEquals(0, finish(write).exitCode, "jclaw.sh shim failed");

        var stub = tmp.resolve("stub");
        Files.writeString(stub, "#!/bin/sh\n/bin/pwd -P\nfor a in \"$@\"; do printf '[%s]\\n' \"$a\"; done\n");
        assertTrue(stub.toFile().setExecutable(true));
        var shim = bin.resolve("jclaw");
        var text = Files.readString(shim);
        var target = "\"" + REPO.resolve("jclaw.sh") + "\"";
        assertTrue(text.contains(target), () -> "the shim no longer execs " + target + ":\n" + text);
        Files.writeString(shim, text.replace(target, "\"" + stub + "\""));

        var command = new ArrayList<>(List.of("/bin/bash", "-c", launcher, "launcher", dir.toString(), shim.toString()));
        command.addAll(List.of(args));
        var done = finish(new ProcessBuilder(command).directory(tmp.toFile()));
        assertEquals(0, done.exitCode, () -> "the shim exited non-zero:\n" + done.run.err());
        return done.run;
    }

    private record Finished(int exitCode, Run run) {}

    private static Finished finish(ProcessBuilder pb) throws Exception {
        var p = pb.start();
        p.getOutputStream().close();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        var err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(Duration.ofSeconds(30)), "the process hung");
        return new Finished(p.exitValue(), new Run(out, err));
    }
}
