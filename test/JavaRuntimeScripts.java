import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import play.Play;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs jclaw.sh's functions for the Java JClaw keeps in its install, as written, in a scratch one. */
public final class JavaRuntimeScripts {

    private static final List<String> FUNCTIONS = List.of("native_path", "jre_javas_in", "jre_parent",
            "jre_beside_note", "use_bundled_jre", "jre_mark", "earlier_release_ran", "bring_jre_in", "keeps_jre_beside",
            "jre_for_older_release", "sha256_file", "conf_jvm_modules", "java_version_line", "check_java", "check_java_modules",
            "check_play", "check_prereqs", "is_container",
            "jre_status", "jre_record_unrunnable", "jre_version_norm", "jre_reported_version", "jre_reported_build",
            "jre_reported_vendor", "jre_zip_tool", "jre_install_staged", "apply_staged_jre", "restart_status",
            "restart_phase_end", "restart_phase", "aot_fingerprint", "upgrade_install_kind", "stays_in_place", "move_entries",
            "upgrade_swap_in");
    private static final List<String> VARIABLES = List.of("JRE_MAJOR", "UPGRADE_DIR", "UPGRADE_STAYS");

    /** The steps of {@code jclaw.sh start} that choose its Java, in its order. */
    public static final String START = "use_bundled_jre; check_prereqs; apply_staged_jre";

    private JavaRuntimeScripts() {}

    /** jclaw.sh, which takes this host for a container only where {@code JCLAW_CONTAINER} says so, and not because the suite runs in one. */
    public static String script() throws IOException {
        return Files.readString(repo().resolve("jclaw.sh")).replace("/.dockerenv", "/no/such/.dockerenv");
    }

    /**
     * What {@code commands} print in the install {@code dir}, which the script calls {@code real} once it has followed the
     * links in it. The stubs go in {@code tmp}.
     */
    public static String run(Path tmp, Path dir, Path real, Map<String, String> env, String commands) throws Exception {
        var script = script();
        var harness = new StringBuilder("set -euo pipefail\nSCRIPT_DIR='" + dir + "'\nREAL_DIR='" + real
                + "'\nIS_WINDOWS=" + env.getOrDefault("IS_WINDOWS", "0") + "\n");
        for (var name : VARIABLES) {
            var m = Pattern.compile("(?m)^" + Pattern.quote(name) + "=.*\\n").matcher(script);
            assertTrue(m.find(), "jclaw.sh no longer sets " + name);
            harness.append(m.group());
        }
        for (var name : FUNCTIONS) {
            var m = Pattern.compile("(?ms)^" + Pattern.quote(name) + "\\(\\) \\{\\n.*?^\\}\\n").matcher(script);
            assertTrue(m.find(), "jclaw.sh no longer defines " + name);
            harness.append(m.group());
        }
        harness.append(commands).append('\n');
        return run(tmp, dir, env, List.of("/bin/bash", "-c", harness.toString()));
    }

    /** What {@code command}, run by a shell in {@code install}, prints there, with this repository's jclaw.sh put in that folder. */
    public static String runInstalled(Path tmp, Path install, Map<String, String> env, String command) throws Exception {
        executable(install.resolve("jclaw.sh"), script());
        return run(tmp, install, env, List.of("/bin/sh", "-c", command));
    }

    /** The command by which the Docker image calls jclaw.sh each time a container starts, before it starts JClaw itself. */
    public static String imageStart() throws IOException {
        var m = Pattern.compile("&& \\{ (bash \\./jclaw\\.sh .*?) \\|\\| true; \\} && exec \\./play run ")
                .matcher(Files.readString(repo().resolve("Dockerfile")));
        assertTrue(m.find(), "the image no longer starts with a call of jclaw.sh");
        return m.group(1);
    }

    private static String run(Path tmp, Path dir, Map<String, String> env, List<String> command) throws Exception {
        var pb = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        var penv = pb.environment();
        for (var name : List.of("JCLAW_JRE_SKIP", "JCLAW_CONTAINER", "JCLAW_INSTALL_PATH", "JCLAW_AOT_DIR", "JAVA_HOME", "SYSTEMROOT")) {
            penv.remove(name);
        }
        penv.put("STUB_CALLS", tmp.resolve("calls.log").toString());
        penv.put("PATH", stubs(tmp) + File.pathSeparator + System.getenv("PATH"));
        for (var e : env.entrySet()) {
            if (e.getKey().equals("PATH")) penv.put("PATH", stubs(tmp) + File.pathSeparator + e.getValue());
            else if (!e.getKey().equals("IS_WINDOWS")) penv.put(e.getKey(), e.getValue());
        }
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(Duration.ofSeconds(60)), "the harness hung");
        assertEquals(0, p.exitValue(), () -> "the harness exited non-zero:\n" + out);
        return out;
    }

    /** play, which a start looks for, and cygpath for the Windows branch: Git Bash's paths are already this test's paths. */
    private static Path stubs(Path tmp) throws IOException {
        var bin = tmp.resolve("stubs");
        if (!Files.isDirectory(bin)) {
            Files.createDirectories(bin);
            executable(bin.resolve("play"), "#!/bin/sh\n");
            executable(bin.resolve("cygpath"), "#!/bin/sh\neval \"last=\\${$#}\"\nprintf '%s\\n' \"$last\"\n");
        }
        return bin;
    }

    /** A tarball of {@code files} by their names in it, each {@code bin/java} executable. */
    public static byte[] tarGz(Map<String, String> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(bytes))) {
            for (var f : files.entrySet()) {
                var data = f.getValue().getBytes(StandardCharsets.UTF_8);
                var entry = new TarArchiveEntry(f.getKey());
                entry.setSize(data.length);
                entry.setMode(f.getKey().endsWith("/bin/java") ? 0100755 : 0100644);
                tar.putArchiveEntry(entry);
                tar.write(data);
                tar.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    public static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    public static void executable(Path file, String body) throws IOException {
        Files.writeString(file, body);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    public static void copy(Path from, Path to) throws IOException {
        try (var files = Files.walk(from)) {
            for (var file : files.toList()) Files.copy(file, to.resolve(from.relativize(file)), StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    public static Path repo() {
        return Path.of(Play.applicationPath.getAbsolutePath());
    }
}
