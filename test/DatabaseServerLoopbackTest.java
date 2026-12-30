import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.h2.tools.Shell;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The H2 server that {@code AUTO_SERVER} (db.url) starts in the first JVM to open the database takes connections on
 * loopback only. H2 starts it with {@code -tcpAllowOthers}, so only {@code -Dh2.bindAddress} keeps it off the other
 * interfaces, and every JVM jclaw.sh or the Docker image starts on the database has to carry it. The holder JVMs here
 * are H2's own Shell, the tool {@code jclaw.sh reset} runs, held open on a scratch database.
 */
class DatabaseServerLoopbackTest extends UnitTest {

    private static final String FLAG = "-Dh2.bindAddress=127.0.0.1";
    private static final String BACKEND_PORT = "19000";

    @TempDir Path tmp;

    private final List<Process> holders = new ArrayList<>();
    private final List<Long> devJvms = new ArrayList<>();

    @AfterEach
    void stopWhatIsLeft() throws Exception {
        for (var holder : holders) release(holder);
        for (var pid : devJvms) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
    }

    @Test
    void aJvmStartedWithTheFlagServesTheDatabaseOnLoopbackOnly() throws Exception {
        var lan = lanAddress();
        int port = hold(tmp.resolve("db"), List.of(FLAG));

        assertEquals(List.of("loopback answers", "LAN refused"), reach(lan, port));
    }

    @Test
    void aJvmStartedWithoutTheFlagServesTheDatabaseOnEveryInterface() throws Exception {
        var lan = lanAddress();
        int port = hold(tmp.resolve("db"), List.of());

        assertEquals(List.of("loopback answers", "LAN answers"), reach(lan, port));
    }

    @Test
    void resetClearsTheHashThroughTheLoopbackServerWhileTheInstanceHoldsTheDatabase() throws Exception {
        var home = Files.createDirectories(tmp.resolve("reset"));
        var db = Files.createDirectories(home.resolve("data")).resolve("jclaw");
        try (var c = DriverManager.getConnection(url(db), "", ""); var s = c.createStatement()) {
            s.execute("CREATE TABLE config (config_key VARCHAR(255) PRIMARY KEY, config_value VARCHAR(255))");
            s.execute("INSERT INTO config VALUES ('auth.admin.passwordHash', 'a-hash'), ('ui.theme', 'dark')");
        }
        var holder = holder(db, List.of(FLAG));
        stub("java", "#!/bin/bash\nprintf '%s\\n' \"$@\" > \"$STUB_ARGS/java\"\nexec \"$REAL_JAVA\" \"$@\"\n");

        var run = script(home, Map.of("JCLAW_RESET_YES", "1", "STUB_H2_JAR", h2Jar()),
                List.of("do_reset", "native_path", "prompt_reset_confirmation"), """
                        docker_jclaw_running() { return 1; }
                        check_java() { :; }
                        locate_h2_jar() { printf '%s\\n' "$STUB_H2_JAR"; }
                        """, "do_reset");
        assertEquals(0, run.exit(), run.out());
        var java = Files.readAllLines(args().resolve("java"));
        assertEquals(List.of(FLAG), java.subList(0, java.indexOf("-cp")), "the JVM options reset's Shell starts with");

        release(holder);
        try (var c = DriverManager.getConnection(url(db), "", "");
             var rows = c.createStatement().executeQuery("SELECT config_key FROM config ORDER BY config_key")) {
            var keys = new ArrayList<String>();
            while (rows.next()) keys.add(rows.getString(1));
            assertEquals(List.of("ui.theme"), keys);
        }
    }

    /**
     * Also pins jclaw.sh's {@code AWT_HEADLESS} ({@code HeadlessJvmTest}, JF-1095), {@code NETTY_NATIVE_DIR}
     * ({@code NativeLibraryFolderTest}, JF-1474) and {@code ROOT_LOCALE} ({@code DefaultLocaleTest}) flags on the dev start.
     */
    @Test
    void theDevStartGivesTheJvmTheLoopbackHeadlessNativeFolderAndLocaleFlagsWithHttpsAndWithout() throws Exception {
        var flags = new ArrayList<>(List.of("run", "--http.port=" + BACKEND_PORT, FLAG, HeadlessJvmTest.FLAG,
                NativeLibraryFolderTest.FLAG, NativeLibraryFolderTest.BROTLI_FLAG, NativeLibraryFolderTest.LIBRARY_PATH_FLAG));
        flags.addAll(DefaultLocaleTest.FLAGS);
        assertEquals(flags, devStart(false));
        flags.add("-Dhttps.port=9443");
        assertEquals(flags, devStart(true));
    }

    @Test
    void theDockerImageGivesTheFlagToTheCacheTrainingRunAndTheServer() throws Exception {
        var cmd = Pattern.compile("(?m)^CMD (\\[.*])$").matcher(Files.readString(repo().resolve("Dockerfile")));
        assertTrue(cmd.find(), "the Dockerfile has no exec-form CMD");
        var argv = JsonParser.parseString(cmd.group(1)).getAsJsonArray().asList().stream()
                .map(JsonElement::getAsString).toList();

        var app = Files.createDirectories(tmp.resolve("app"));
        for (var name : List.of("jclaw.sh", "play")) {
            executable(app.resolve(name), "#!/bin/bash\nprintf '%s' \"$JAVA_TOOL_OPTIONS\" > \"$STUB_ARGS/" + name + " $1\"\n");
        }
        var pb = new ProcessBuilder(argv).directory(app.toFile()).redirectErrorStream(true)
                .redirectOutput(tmp.resolve("cmd.out").toFile());
        pb.environment().keySet().removeIf(k -> k.equals("JAVA_TOOL_OPTIONS") || k.startsWith("JCLAW_"));
        pb.environment().put("STUB_ARGS", args().toString());
        var p = pb.start();
        assertTrue(p.waitFor(Duration.ofSeconds(60)), "the CMD hung");
        assertEquals(0, p.exitValue(), Files.readString(tmp.resolve("cmd.out")));

        var withFlag = new TreeMap<String, Boolean>();
        try (var recorded = Files.list(args())) {
            for (var file : recorded.toList()) {
                withFlag.put(file.getFileName().toString(), List.of(Files.readString(file).split(" ")).contains(FLAG));
            }
        }
        assertEquals(Map.of("jclaw.sh aot-cache", true, "play run", true), withFlag);
    }

    /** {@code play run}'s arguments from jclaw.sh's dev start, backend only, with the certificates valid or not. */
    private List<String> devStart(boolean https) throws Exception {
        var home = Files.createDirectories(tmp.resolve(https ? "dev-https" : "dev-http"));
        Files.createDirectories(home.resolve("conf"));
        Files.writeString(home.resolve("conf/application.conf"), "application.secret=${PLAY_SECRET}\n");
        Files.createDirectories(home.resolve("logs"));
        Files.deleteIfExists(args().resolve("play"));
        // The stub stays alive, as the JVM would, so the start's liveness check passes; curl stands in for the JVM answering.
        stub("play", "#!/bin/bash\nprintf '%s\\n' \"$@\" > \"$STUB_ARGS/.play\"\nmv \"$STUB_ARGS/.play\" \"$STUB_ARGS/play\"\nexec sleep 60\n");
        stub("curl", "#!/bin/sh\nexit 0\n");

        var run = script(home, https ? Map.of("STUB_HTTPS", "1") : Map.of(), List.of("do_start_dev"), """
                narrator_reap_stale() { :; }
                port_answers() { return 1; }
                check_stale_h2_lock_or_exit() { :; }
                ensure_env_for_start() { :; }
                load_env_file() { :; }
                require_application_secret() { :; }
                validate_pnpm_pin() { :; }
                kill_tree() { kill "$1" 2>/dev/null || true; }
                certs_valid() { [[ -n "${STUB_HTTPS:-}" ]]; }
                """, "do_start_dev");
        assertEquals(0, run.exit(), run.out());
        devJvms.add(Long.parseLong(Files.readString(home.resolve("server.pid")).strip()));
        var recorded = args().resolve("play");
        AwaitFixture.await().untilAsserted(() -> assertTrue(Files.exists(recorded), "the start never ran play"));
        return Files.readAllLines(recorded);
    }

    /** Opens the database in a JVM of its own, as the instance does, and returns the port its server answers on. */
    private int hold(Path db, List<String> jvmOptions) throws Exception {
        holder(db, jvmOptions);
        return serverPort(db.resolveSibling(db.getFileName() + ".lock.db"));
    }

    private Process holder(Path db, List<String> jvmOptions) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        command.addAll(jvmOptions);
        command.addAll(List.of("-cp", h2Jar(), "org.h2.tools.Shell", "-url", url(db) + ";AUTO_SERVER=TRUE"));
        var pb = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(tmp.resolve(db.getFileName() + "-holder.out").toFile());
        pb.environment().remove("JAVA_TOOL_OPTIONS");
        // The Shell holds its connection until its input ends, which release() does.
        var holder = pb.start();
        holders.add(holder);
        var lock = db.resolveSibling(db.getFileName() + ".lock.db");
        AwaitFixture.await().untilAsserted(() -> assertTrue(serverPort(lock) > 0,
                "the holder's H2 server never wrote its port to " + lock));
        return holder;
    }

    private static void release(Process holder) throws Exception {
        if (!holder.isAlive()) return;
        holder.getOutputStream().close();
        if (!holder.waitFor(Duration.ofSeconds(30))) holder.destroyForcibly().waitFor(Duration.ofSeconds(10));
    }

    /** The lock file's {@code server=localhost:<port>}, which H2 writes once its server listens; 0 until then. */
    private static int serverPort(Path lock) {
        var props = new Properties();
        try (var in = Files.newInputStream(lock)) {
            props.load(in);
            var server = props.getProperty("server", "");
            return server.isEmpty() ? 0 : Integer.parseInt(server.substring(server.lastIndexOf(':') + 1));
        } catch (IOException | NumberFormatException _) {
            return 0;
        }
    }

    private static List<String> reach(InetAddress lan, int port) throws IOException {
        return List.of("loopback " + answer(InetAddress.getByName("127.0.0.1"), port), "LAN " + answer(lan, port));
    }

    private static String answer(InetAddress address, int port) throws IOException {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 5_000);
            return "answers";
        } catch (ConnectException _) {
            return "refused";
        }
    }

    /** An IPv4 address of this host's own that is not loopback: a connection to it comes from off loopback. */
    private static InetAddress lanAddress() throws SocketException {
        for (var nic : NetworkInterface.networkInterfaces().toList()) {
            if (!nic.isUp() || nic.isLoopback() || nic.isPointToPoint()) continue;
            for (var address : nic.inetAddresses().toList()) {
                if (address instanceof Inet4Address && !address.isLinkLocalAddress()) return address;
            }
        }
        assumeTrue(false, "this host has no non-loopback IPv4 address to connect from");
        throw new AssertionError();
    }

    private Run script(Path home, Map<String, String> env, List<String> functions, String stubs, String command) throws Exception {
        var source = Files.readString(repo().resolve("jclaw.sh"));
        var harness = new StringBuilder("set -euo pipefail\nSCRIPT_DIR='" + home + "'\nIS_WINDOWS=0\nBACKEND_PORT="
                + BACKEND_PORT + "\nBACKEND_ONLY=true\nINVOKE=./jclaw.sh\n");
        // Not asserted: a script without one must fail on the JVM's arguments, which name what is missing.
        for (var setting : List.of("H2_BIND_LOOPBACK", "AWT_HEADLESS", "NETTY_NATIVE_DIR", "BROTLI_NATIVE_DIR", "NATIVE_LIBRARY_PATH", "ROOT_LOCALE")) {
            var flag = Pattern.compile("(?m)^" + setting + "=.*$").matcher(source);
            if (flag.find()) harness.append(flag.group()).append('\n');
        }
        for (var name : functions) {
            var m = Pattern.compile("(?ms)^" + Pattern.quote(name) + "\\(\\) \\{\\n.*?^\\}\\n").matcher(source);
            assertTrue(m.find(), "jclaw.sh no longer defines " + name);
            harness.append(m.group());
        }
        harness.append(stubs).append("cd '").append(home).append("'\n").append(command).append('\n');

        var pb = new ProcessBuilder("/bin/bash", "-c", harness.toString()).redirectErrorStream(true)
                .redirectOutput(tmp.resolve("script.out").toFile());
        var penv = pb.environment();
        penv.remove("JAVA_TOOL_OPTIONS");
        penv.put("PATH", bin() + File.pathSeparator + System.getenv("PATH"));
        penv.put("REAL_JAVA", Path.of(System.getProperty("java.home"), "bin", "java").toString());
        penv.put("STUB_ARGS", args().toString());
        penv.putAll(env);
        var p = pb.start();
        assertTrue(p.waitFor(Duration.ofMinutes(2)), "the script hung");
        return new Run(p.exitValue(), Files.readString(tmp.resolve("script.out")));
    }

    private record Run(int exit, String out) {}

    private void stub(String name, String body) throws IOException {
        executable(bin().resolve(name), body);
    }

    private Path bin() throws IOException {
        return Files.createDirectories(tmp.resolve("bin"));
    }

    private Path args() throws IOException {
        return Files.createDirectories(tmp.resolve("args"));
    }

    private static String url(Path db) {
        return "jdbc:h2:file:" + db + ";MODE=MYSQL";
    }

    /** The H2 jar the application runs on. */
    private static String h2Jar() throws Exception {
        return Path.of(Shell.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static void executable(Path file, String body) throws IOException {
        Files.writeString(file, body);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private static Path repo() {
        return Path.of(Play.applicationPath.getAbsolutePath());
    }
}
