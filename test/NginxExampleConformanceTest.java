import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * {@code conf/nginx.example.conf} against what production runs: Play alone, on {@code http.port}, with its WebSockets
 * where {@code conf/routes} puts them (JF-981).
 */
class NginxExampleConformanceTest extends UnitTest {

    private static final Pattern LOCATION = Pattern.compile("(?m)^\\s*+location\\s++([^{]*[^{\\s])\\s*+\\{([^}]*+)\\}");
    private static final Pattern PROXY_PASS = Pattern.compile("\\bproxy_pass\\s++([^;]++);");
    private static final Pattern UPGRADE_MAP = Pattern.compile(
            "(?ms)^map \\$http_upgrade \\$connection_upgrade \\{\\n(.*?)^\\}");
    private static final Pattern PORT = Pattern.compile("(?m)^http\\.port=(\\d+)$");
    private static final Pattern SOCKET_ROUTE = Pattern.compile("(?m)^WS\\s+(\\S+)");

    @Test
    void everyRequestGoesToThePortPlayListensOn() throws IOException {
        var play = "http://127.0.0.1:" + groups(PORT, read("conf/application.conf")).getFirst();

        assertEquals(Map.of("/", List.of(play), "/api/", List.of(play + "/api/")), locations().entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> groups(PROXY_PASS, e.getValue()))));
        assertEquals(2, groups(PROXY_PASS, example()).size(),
                "the example proxies from somewhere other than the locations checked above");
    }

    @Test
    void theLocationThatServesAWebSocketRoutePassesItsUpgradeOn() throws IOException {
        var locations = locations();
        var sockets = groups(SOCKET_ROUTE, read("conf/routes"));
        assertTrue(sockets.contains("/api/voice"), () -> "the voice socket is not among " + sockets);

        for (var socket : sockets) {
            var serving = locations.keySet().stream().filter(socket::startsWith)
                    .max(Comparator.comparingInt(String::length)).orElseThrow();
            var directives = locations.get(serving).lines().map(String::strip).toList();
            for (var needed : List.of("proxy_http_version 1.1;", "proxy_set_header Upgrade $http_upgrade;",
                    "proxy_set_header Connection $connection_upgrade;")) {
                assertTrue(directives.contains(needed),
                        () -> socket + " never opens behind location " + serving + ", which lacks: " + needed);
            }
        }
    }

    @Test
    void onlyARequestThatAsksToUpgradeIsSentOnAsOne() throws IOException {
        var maps = groups(UPGRADE_MAP, example());

        assertEquals(List.of(List.of("default upgrade;", "'' close;")), maps.stream()
                .map(map -> map.lines().map(line -> line.strip().replaceAll("\\s+", " ")).toList()).toList());
    }

    /** Each location's body by its prefix, with the modifier in front of it if it has one, up to its first closing brace. */
    private static Map<String, String> locations() throws IOException {
        return LOCATION.matcher(example()).results()
                .collect(Collectors.toUnmodifiableMap(m -> m.group(1), m -> m.group(2)));
    }

    /** The example without its comments, whose text may hold a brace. */
    private static String example() throws IOException {
        return read("conf/nginx.example.conf").replaceAll("#.*", "");
    }

    private static List<String> groups(Pattern pattern, String text) {
        return pattern.matcher(text).results().map((MatchResult m) -> m.group(1)).toList();
    }

    private static String read(String file) throws IOException {
        return Files.readString(Play.applicationPath.toPath().resolve(file));
    }
}
