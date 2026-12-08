import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.FetchSidecarManager;
import services.StealthSidecarManager;
import tools.scrape.WebScrapeSettings;

import java.util.List;

/** Write-time rules for the web_scrape.* keys; WebScrapeSettingsRowsConformanceTest checks each has a Settings row. */
class WebScrapeSettingsTest extends UnitTest {

    private static String reject(String key, String value) {
        return WebScrapeSettings.rejectionFor(key, value);
    }

    @Test
    void pagesAndTimeoutMustBeAtLeastOne() {
        for (var key : List.of(WebScrapeSettings.MAX_PAGES, WebScrapeSettings.TIMEOUT_SECONDS)) {
            assertNotNull(reject(key, "0"), key);
            assertNotNull(reject(key, "ten"), key);
            assertNull(reject(key, "1"), key);
        }
    }

    @Test
    void zeroIsALegitimateValueForTheOtherLimits() {
        for (var key : List.of(WebScrapeSettings.MAX_DEPTH, WebScrapeSettings.MAX_ESCALATIONS,
                WebScrapeSettings.MAX_SITEMAP_URLS, WebScrapeSettings.MAX_SITEMAP_DOCUMENTS)) {
            assertNull(reject(key, "0"), key);
            assertNotNull(reject(key, "-1"), key);
            assertNotNull(reject(key, ""), key);
        }
    }

    @Test
    void concurrencyIsBoundedAtBothEnds() {
        assertNotNull(reject(WebScrapeSettings.CONCURRENCY, "0"));
        assertNull(reject(WebScrapeSettings.CONCURRENCY, "1"));
        assertNull(reject(WebScrapeSettings.CONCURRENCY, "16"));
        assertNotNull(reject(WebScrapeSettings.CONCURRENCY, "17"));
    }

    @Test
    void theBackgroundJobLimitsAreWholeNumbersOfAtLeastOne() {
        for (var key : List.of(WebScrapeSettings.JOB_MAX_PAGES, WebScrapeSettings.JOB_MAX_MINUTES)) {
            assertNotNull(reject(key, "0"), key);
            assertNotNull(reject(key, "an hour"), key);
            assertNull(reject(key, "1"), key);
            assertNull(reject(key, "5000"), key);
        }
        assertNotNull(reject(WebScrapeSettings.JOB_MAX_CONCURRENT, "0"));
        assertNull(reject(WebScrapeSettings.JOB_MAX_CONCURRENT, "1"));
        assertNull(reject(WebScrapeSettings.JOB_MAX_CONCURRENT, "8"));
        assertNotNull(reject(WebScrapeSettings.JOB_MAX_CONCURRENT, "9"), "each running job has its own worker pool");
    }

    @Test
    void togglesTakeOnlyTrueOrFalse() {
        for (var key : List.of(WebScrapeSettings.RESPECT_ROBOTS, WebScrapeSettings.SEED_FROM_SITEMAP,
                StealthSidecarManager.CFG_ENABLED, StealthSidecarManager.CFG_SOLVE_TURNSTILE, FetchSidecarManager.CFG_ENABLED)) {
            assertNull(reject(key, "true"), key);
            assertNull(reject(key, "FALSE"), key);
            // The reader treats anything but "false" as on, so a typo would silently stay on.
            assertNotNull(reject(key, "no"), key);
        }
    }

    @Test
    void theImpersonationProfileMustBeShapedLikeOne() {
        for (var profile : List.of("chrome", "chrome146", "safari18_0_ios", "edge_101")) {
            assertNull(reject(FetchSidecarManager.CFG_PROFILE, profile), profile);
        }
        for (var profile : List.of("", "Chrome", "chrome 146", "--model")) {
            assertNotNull(reject(FetchSidecarManager.CFG_PROFILE, profile), profile);
        }
    }

    @Test
    void languageMustBeAnHreflangCode() {
        for (var ok : List.of("en", "ja", "pt-BR", "zh-Hant")) {
            assertNull(reject(WebScrapeSettings.LANGUAGE, ok), ok);
        }
        for (var bad : List.of("", "english", "en_GB", "en\r\nX-Injected: 1")) {
            assertNotNull(reject(WebScrapeSettings.LANGUAGE, bad), bad);
        }
    }

    @Test
    void theProxyKeysAreCheckedWhenWritten() {
        assertNull(WebScrapeSettings.rejectionFor(WebScrapeSettings.PROXY_URL, ""), "empty turns the proxy off");
        assertNull(WebScrapeSettings.rejectionFor(WebScrapeSettings.PROXY_URL, "http://proxy.example:8080"));
        assertNotNull(WebScrapeSettings.rejectionFor(WebScrapeSettings.PROXY_URL, "ftp://proxy.example:21"));
        assertNotNull(WebScrapeSettings.rejectionFor(WebScrapeSettings.PROXY_URL, "http://u:p@proxy.example:8080"),
                "credentials in the URL would be returned unmasked on every config read");
        assertNotNull(WebScrapeSettings.rejectionFor(WebScrapeSettings.PROXY_ENABLED, "maybe"));
        assertNotNull(WebScrapeSettings.rejectionFor(WebScrapeSettings.PROXY_PASSWORD, "pass\nword"));
    }
}
