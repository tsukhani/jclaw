import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** A rule over all of app/: every web_scrape.* key the code reads has a row in Settings > Web Scraping or Proxy Providers. */
class WebScrapeSettingsRowsConformanceTest extends UnitTest {

    @Test
    void everyWebScrapeKeyInTheCodeHasASettingsRow() throws IOException {
        var root = Path.of(Play.applicationPath.getAbsolutePath());
        // The proxy's keys live in Proxy Providers, which composes them from a provider's fields.
        var panel = Files.readString(root.resolve("frontend/components/settings/SettingsWebScrapePanel.vue"))
                + Files.readString(root.resolve("frontend/components/settings/SettingsProxyProvidersPanel.vue"));
        // Dotted segments included: web_scrape.proxy.url matched nothing under [a-z0-9-]+ alone.
        var literal = Pattern.compile("\"(web_scrape\\.[a-z0-9-]+(?:\\.[a-z0-9-]+)*)\"");
        var keys = new TreeSet<String>();
        try (var files = Files.walk(root.resolve("app"))) {
            for (var file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                var m = literal.matcher(Files.readString(file));
                while (m.find()) {
                    keys.add(m.group(1));
                }
            }
        }

        // A sidecar's config prefix is a namespace for keys built at runtime, not a key.
        var namespaces = keys.stream().filter(k -> keys.stream().anyMatch(o -> o.startsWith(k + "."))).toList();
        namespaces.forEach(keys::remove);
        assertTrue(keys.size() >= 10, "the scan must find the keys it guards, found " + keys);
        var missing = keys.stream().filter(k -> !panel.contains("'" + k + "'")).toList();
        assertEquals(List.of(), missing, "web_scrape keys in neither Settings > Web Scraping nor Proxy Providers");
    }
}
