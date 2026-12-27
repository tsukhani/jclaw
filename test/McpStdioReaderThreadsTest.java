import mcp.transport.McpStdioTransport;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * A stdio MCP server's readers block on its pipes, and a pipe read cannot unmount a virtual thread: on the live
 * instance 18 servers held 36 of the scheduler's 45 carriers (JF-1513). They run on platform threads instead.
 */
class McpStdioReaderThreadsTest extends UnitTest {

    /**
     * Each platform thread whose name ends with {@code suffix}, as "daemon" or "user". {@link Thread#getAllStackTraces}
     * lists platform threads only, so a virtual reader is absent here.
     */
    private static Map<String, String> platformThreadsEndingWith(String suffix) {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().endsWith(suffix))
                .collect(Collectors.toMap(Thread::getName, t -> t.isDaemon() ? "daemon" : "user", (_, last) -> last,
                        TreeMap::new));
    }

    @Test
    void bothReadersOfAStdioServerAreDaemonPlatformThreads() throws Exception {
        var name = "jf1513-" + System.nanoTime();
        try (var transport = new McpStdioTransport(name, List.of("/bin/sh", "-c", "exec sleep 30"), Map.of(), List.of())) {
            transport.start(_ -> { }, _ -> { });
            assertEquals(Map.of("mcp-stdio-" + name, "daemon", "mcp-stderr-" + name, "daemon"),
                    platformThreadsEndingWith(name));
        }
    }
}
