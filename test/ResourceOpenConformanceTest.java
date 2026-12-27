import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.TryTree;
import com.sun.source.util.TreePath;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * A file, socket or database connection left open is held until the JVM ends, and no other check reports one since
 * Sonar removed its rule (S2095) in 26.11, but for what Error Prone's StreamResourceLeak covers (JF-1643). So whatever
 * in {@code app/} opens one, by the names below, is in the header of a {@code try}, or in {@link #CLOSED_ANOTHER_WAY}. The
 * source is read with no types, so an opener of another name passes, and so do a thread pool, an HTTP response and an
 * accepted socket. A stream around another, such as a {@code BufferedReader}, is left out: what it reads is judged.
 */
class ResourceOpenConformanceTest extends UnitTest {

    private static final Set<String> MADE = Set.of("FileInputStream", "FileOutputStream", "FileReader", "FileWriter",
            "RandomAccessFile", "ZipFile", "JarFile", "Socket", "ServerSocket", "DatagramSocket");
    private static final Set<String> CALLED = Set.of("newInputStream", "newOutputStream", "newBufferedReader",
            "newBufferedWriter", "newByteChannel", "openStream", "createSocket", "getConnection", "createStatement",
            "prepareStatement", "prepareCall");

    /** A new entry needs the operator's yes, as a suppression of a check does. */
    private static final Map<String, String> CLOSED_ANOTHER_WAY = Map.of(
            "app/services/KeptSkillFiles.java openFile newByteChannel()", "returned open, for its caller to close",
            "app/services/secrets/SecretProxy.java <init> new ServerSocket", "the one listener, open until the JVM ends",
            "app/services/telemetry/TelemetryDataSource.java open getConnection()", "returned open, for its caller to close",
            "app/tools/BrowserScreenProxy.java <init> new ServerSocket", "closed by the proxy's close()",
            "app/tools/BrowserScreenProxy.java dial new Socket", "returned connected, or closed when it does not connect",
            "app/tools/ShellExecTool.java executeCommand open()", "closed in the finally of the try that opens it",
            "app/utils/NoFollowWrite.java newOutputStream newOutputStream()", "returned open, for its caller to close",
            "app/utils/SsrfGuard.java providerSafeSocket new Socket", "returned unconnected, for its caller to close");

    @Test
    void whatAppOpensIsOpenedInATryHeader() throws IOException {
        var found = JavaSources.faults(JavaSources.app(text -> Stream.concat(MADE.stream(), CALLED.stream())
                .anyMatch(text::contains) || text.contains("Channel.open(")), ResourceOpenConformanceTest::openedOutsideATry);

        assertEquals(List.of(), found.entrySet().stream().filter(e -> !CLOSED_ANOTHER_WAY.containsKey(e.getKey()))
                .map(e -> e.getKey() + " at line " + e.getValue()).toList(), "these can stay open: open each in the header "
                + "of a try, as in try (var in = Files.newInputStream(file))");
        assertEquals(new TreeSet<>(CLOSED_ANOTHER_WAY.keySet()), found.keySet(),
                "an entry of CLOSED_ANOTHER_WAY names nothing its method opens any more: delete it");
    }

    @Test
    void onlyAnOpenerOutsideATryHeaderIsReported() throws IOException {
        assertEquals(new TreeMap<>(Map.of(
                "x.java <initializer> openStream()", List.of(2L),
                "x.java neverClosed newBufferedReader()", List.of(15L),
                "x.java closedOnOnePath new FileInputStream", List.of(18L),
                "x.java inTheBody new ZipFile", List.of(24L),
                "x.java inALambda newInputStream()", List.of(28L),
                "x.java returned open()", List.of(30L),
                "x.java statementOutside prepareStatement()", List.of(33L))),
                JavaSources.faults(List.of(JavaSources.of("x.java", """
                        class Probe {
                            Object field = url.openStream();
                            void closed() {
                                try (var in = Files.newInputStream(p)) { work(in); }
                                try (var in = new BufferedReader(new java.io.FileReader(f))) { work(in); }
                                try (var in = Channels.newInputStream(channel); var s = new Socket()) { work(in); }
                                try (var c = db.getConnection(); var q = c.prepareStatement("select 1")) { work(q); }
                                try (var ch = write ? FileChannel.open(p, WRITE) : FileChannel.open(p)) { work(ch); }
                            }
                            void opensNothing() {
                                var text = new BufferedReader(new StringReader("x"));
                                work(Channels.newInputStream(given), door.open(), getConnection());
                            }
                            String neverClosed() {
                                return Files.newBufferedReader(p).readLine();
                            }
                            void closedOnOnePath() {
                                var in = new FileInputStream(f);
                                work(in);
                                in.close();
                            }
                            void inTheBody() {
                                try (var out = Files.newOutputStream(p)) {
                                    work(new ZipFile(f));
                                }
                            }
                            void inALambda() {
                                try (var all = scope(() -> Files.newInputStream(p))) { work(all); }
                            }
                            Object returned() { return FileChannel.open(p); }
                            void statementOutside() {
                                try (var c = db.getConnection()) {
                                    c.prepareStatement("select 1").execute();
                                }
                            }
                        }
                        """)), ResourceOpenConformanceTest::openedOutsideATry));
    }

    private static @Nullable String openedOutsideATry(TreePath at) {
        var opener = opener(at);
        return opener == null || inATryHeader(at) ? null : opener;
    }

    private static @Nullable String opener(TreePath at) {
        if (at.getLeaf() instanceof NewClassTree made) {
            var type = made.getIdentifier() instanceof MemberSelectTree qualified ? qualified.getIdentifier().toString()
                    : made.getIdentifier().toString();
            return MADE.contains(type) ? "new " + type : null;
        }
        if (!(at.getLeaf() instanceof MethodInvocationTree call
                && call.getMethodSelect() instanceof MemberSelectTree select)) return null;
        var name = select.getIdentifier().toString();
        var owner = select.getExpression().toString();
        // Channels wraps a channel something else opened.
        var opens = name.equals("open") ? owner.endsWith("Channel") : CALLED.contains(name) && !owner.equals("Channels");
        return opens ? name + "()" : null;
    }

    private static boolean inATryHeader(TreePath at) {
        for (var path = at; path.getParentPath() != null; path = path.getParentPath()) {
            var around = path.getParentPath().getLeaf();
            if (around instanceof TryTree holder && holder.getResources().contains(path.getLeaf())) return true;
            // A lambda in the header runs later, and what it opens is not the try's to close.
            if (around instanceof BlockTree || around instanceof LambdaExpressionTree || around instanceof ClassTree) return false;
        }
        return false;
    }
}
