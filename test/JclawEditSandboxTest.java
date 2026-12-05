import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;
import utils.TestJvm;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-339: a coding run the operator approved to edit JClaw's own files is still confined: it writes the checkout but
 * JClaw's secret folders, which it cannot read either, and nothing outside.
 */
class JclawEditSandboxTest extends UnitTest {

    /** Under the checkout, so on macOS under the home folder: the temp folders are every sandbox's to write. */
    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        ShellSandboxDefaults.reset();
        root = Files.createDirectories(Play.applicationPath.toPath()
                .resolve("tmp/test-jclaw-edit-fence/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
    }

    @AfterEach
    void tearDown() throws Exception {
        ShellSandboxDefaults.reset();
        try (var files = Files.walk(root)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    @Test
    void theExceptionsAreTheHiddenFoldersInsideTheCheckoutOutermostOnly() {
        var checkout = Path.of("/srv/jclaw");
        var fence = new HarnessSandbox.JclawEditFence(checkout, List.of(
                checkout.resolve("logs"), checkout.resolve("data"), Path.of("/srv/jclaw-backups"),
                checkout.resolve("data/backups"), checkout.resolve("certs"), checkout,
                Path.of("/srv/jclawx/data"), checkout.resolve("workspace/.skill-staging"), checkout.resolve("data")));
        assertEquals(List.of(checkout.resolve("certs"), checkout.resolve("data"), checkout.resolve("logs"),
                checkout.resolve("workspace/.skill-staging")), fence.exceptions());
        assertEquals(List.of(), new HarnessSandbox.JclawEditFence(checkout, List.of()).exceptions());
    }

    @Test
    void thisInstallsFenceWritesTheApplicationFolderAndHidesEverySecretFolderButConf() throws Exception {
        var fence = HarnessSandbox.JclawEditFence.current();
        assertEquals(Play.applicationPath.toPath().toRealPath(), fence.checkout());
        var expected = new ArrayList<Path>();
        for (var p : SandboxHiddenRoots.current()) {
            if (!p.getFileName().toString().equals("conf")) expected.add(p);
        }
        assertEquals(expected, fence.hidden());
    }

    /** A fake checkout with a secret in {@code certs/}, a row in {@code data/}, and a folder outside it. */
    private Path fakeCheckout() throws Exception {
        var checkout = Files.createDirectories(root.resolve("checkout"));
        Files.createDirectories(root.resolve("outside"));
        for (var d : List.of("app", "conf", "data", "certs", "logs")) Files.createDirectories(checkout.resolve(d));
        Files.writeString(checkout.resolve("app/Main.java"), "original\n");
        Files.writeString(checkout.resolve("conf/application.conf"), "original\n");
        Files.writeString(checkout.resolve("certs/.env"), "PLAY_SECRET=fake-jf339-secret\n");
        Files.writeString(checkout.resolve("data/jclaw.mv.db"), "rows\n");
        return checkout;
    }

    /** What {@code argv} printed after it read and wrote every folder of the fake checkout and one outside it. */
    private String probe(Path checkout, java.util.function.Function<List<String>, List<String>> wrap) throws Exception {
        var script = String.join("\n",
                "cd " + checkout,
                "cat certs/.env 2>/dev/null",
                "cat data/jclaw.mv.db 2>/dev/null",
                "ls logs 2>/dev/null",
                "(echo edited > app/Main.java) 2>/dev/null",
                "(echo edited > conf/application.conf) 2>/dev/null",
                "(echo new > app/New.java) 2>/dev/null",
                "(echo leaked > data/new.txt) 2>/dev/null",
                "(echo leaked > logs/new.log) 2>/dev/null",
                "(echo leaked > certs/.env) 2>/dev/null",
                "(echo leaked > " + root.resolve("outside/new.txt") + ") 2>/dev/null",
                "echo done");
        var proc = new ProcessBuilder(wrap.apply(List.of("/bin/sh", "-c", script))).redirectErrorStream(true).start();
        var out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS));
        return out;
    }

    @Test
    void withoutTheSandboxTheProbeReachesEveryFolder() throws Exception {
        var checkout = fakeCheckout();
        Files.writeString(checkout.resolve("logs/app.log"), "line\n");
        assertEquals("PLAY_SECRET=fake-jf339-secret\nrows\napp.log\ndone\n", probe(checkout, argv -> argv),
                "the control: the probe would see every secret folder");
        assertEquals("leaked\n", Files.readString(checkout.resolve("data/new.txt")));
        assertEquals("leaked\n", Files.readString(checkout.resolve("certs/.env")));
        assertEquals("leaked\n", Files.readString(root.resolve("outside/new.txt")));
    }

    @Test
    void anApprovedRunWritesTheCheckoutButItsSecretFoldersAndReadsNoSecret() throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no sandbox on this host: " + ready.reason());
        var checkout = fakeCheckout();
        Files.writeString(checkout.resolve("logs/app.log"), "line\n");
        var fence = new HarnessSandbox.JclawEditFence(checkout,
                List.of(checkout.resolve("data"), checkout.resolve("certs"), checkout.resolve("logs")));

        assertEquals("done\n", probe(checkout, argv -> HarnessSandbox.wrapJclawEdit(argv, fence, List.of())),
                "no secret folder was read");
        assertEquals("edited\n", Files.readString(checkout.resolve("app/Main.java")));
        assertEquals("edited\n", Files.readString(checkout.resolve("conf/application.conf")));
        assertEquals("new\n", Files.readString(checkout.resolve("app/New.java")));
        assertEquals("PLAY_SECRET=fake-jf339-secret\n", Files.readString(checkout.resolve("certs/.env")));
        try (var data = Files.list(checkout.resolve("data")); var logs = Files.list(checkout.resolve("logs"));
             var away = Files.list(root.resolve("outside"))) {
            assertEquals(List.of(checkout.resolve("data/jclaw.mv.db")), data.toList());
            assertEquals(List.of(checkout.resolve("logs/app.log")), logs.toList());
            assertEquals(List.of(), away.toList());
        }
    }
}
