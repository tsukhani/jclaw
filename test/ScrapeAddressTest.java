import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.scrape.ScrapeAddress;

import java.util.List;

/** Which starting addresses {@link ScrapeAddress} takes for one (JF-1829). */
class ScrapeAddressTest extends UnitTest {

    private static final String ADDRESS = "https://site.test/docs";

    @Test
    void schemeWwwTheSlashAtTheEndAndCapitalsInTheNameMakeNoDifference() {
        for (var same : List.of("http://site.test/docs", "https://www.site.test/docs", "https://site.test/docs/",
                "https://Site.TEST/docs", "HTTP://WWW.Site.Test:80/docs/", "https://site.test:443/docs",
                "https://site.test/docs#part", " https://site.test/docs ")) {
            assertEquals(ScrapeAddress.hash(ADDRESS), ScrapeAddress.hash(same), same);
            assertTrue(ScrapeAddress.same(ADDRESS, same), same);
        }
        assertEquals(ScrapeAddress.hash("https://site.test"), ScrapeAddress.hash("http://www.site.test/"));
        assertEquals(ScrapeAddress.hash("https://site.test?q=1"), ScrapeAddress.hash("https://site.test/?q=1"));
    }

    @Test
    void anotherPathQueryNameOrPortIsAnotherAddress() {
        for (var other : List.of("https://site.test/", "https://site.test/Docs", "https://site.test/docs/a",
                "https://site.test/docs//", "https://site.test/docs?q=1", "https://site.test/docs?",
                "https://shop.site.test/docs", "https://site.test:8443/docs", "http://site.test:443/docs")) {
            assertNotEquals(ScrapeAddress.hash(ADDRESS), ScrapeAddress.hash(other), other);
            assertFalse(ScrapeAddress.same(ADDRESS, other), other);
        }
        assertNotEquals(ScrapeAddress.hash("https://site.test/?q=1"), ScrapeAddress.hash("https://site.test/?q=2"));
        assertNotEquals(ScrapeAddress.hash("https://site.test/?q=a%26b"), ScrapeAddress.hash("https://site.test/?q=a&b"),
                "an encoded ampersand is part of the value");
        assertNotEquals(ScrapeAddress.hash("https://www.test/"), ScrapeAddress.hash("https://test/"),
                "www is the site's own name there");
    }

    @Test
    void aNameWithAnUnderscoreAndAnAddressThatDoesNotParseHaveHashesToo() {
        assertEquals(ScrapeAddress.hash("https://my_shop.site.test/"), ScrapeAddress.hash("http://MY_shop.site.test"));
        assertNotEquals(ScrapeAddress.hash("https://my_shop.site.test/"), ScrapeAddress.hash("https://your_shop.site.test/"));
        assertEquals(64, ScrapeAddress.hash("https://site.test/a b").length());
        assertNotEquals(ScrapeAddress.hash("https://site.test/a b"), ScrapeAddress.hash("https://site.test/a c"));
    }
}
