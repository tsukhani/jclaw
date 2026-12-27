import tools.MainFenceLandlock;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Which Landlock scopes this host's kernel takes (JF-793), asked by python3 or Perl with none of JClaw's code, so a
 * test skips on a kernel that offers none and still fails where the fence leaves out one the kernel takes.
 */
public final class MainFenceLandlockFixture {

    /** {@code LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET} and {@code LANDLOCK_SCOPE_SIGNAL}, from {@code linux/landlock.h}. */
    public static final int ABSTRACT = 1;
    public static final int SIGNAL = 2;

    private static final String BY_PYTHON = """
            import ctypes, struct, sys
            libc = ctypes.CDLL(None, use_errno=True)
            attr = struct.pack("QQQ", 0, 0, int(sys.argv[1]))
            print("taken" if libc.syscall(444, attr, 24, 0) >= 0 else "refused, errno %d" % ctypes.get_errno())
            """;

    private static final String BY_PERL = """
            print syscall(444, pack("Q3", 0, 0, $ARGV[0]), 24, 0) >= 0 ? "taken" : "refused, errno " . ($! + 0);
            """;

    /** What the step's probe prints on a kernel that offers neither scope. */
    public static final List<String> NO_SCOPES = List.of("/bin/echo",
            "landlock missing=LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET,LANDLOCK_SCOPE_SIGNAL why=its Landlock is ABI 4");

    private MainFenceLandlockFixture() {}

    /** Runs {@code body}, on this thread, behind the fence a kernel without the scopes gets. */
    public static <T> T withoutScopes(Supplier<T> body) {
        return MainFenceLandlock.callWithProbeForTest(NO_SCOPES, body);
    }

    /** What the kernel answers to a ruleset with {@code scopes}: {@code taken}, or the errno it refused it with. */
    public static String answer(int scopes) throws Exception {
        var ask = Files.isExecutable(Path.of("/usr/bin/python3")) ? List.of("/usr/bin/python3", "-c", BY_PYTHON)
                : List.of("/usr/bin/perl", "-e", BY_PERL);
        var process = new ProcessBuilder(ask.getFirst(), ask.get(1), ask.get(2), Integer.toString(scopes))
                .redirectErrorStream(true).start();
        var answer = new String(process.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).strip();
        process.waitFor();
        return answer;
    }

    public static boolean takes(int scopes) throws Exception {
        return answer(scopes).equals("taken");
    }

    public static void assumeScopes(int scopes) throws Exception {
        var answer = answer(scopes);
        assumeTrue(answer.equals("taken"), "this kernel takes no Landlock scope " + scopes + ": " + answer);
    }
}
