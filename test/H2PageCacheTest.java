import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * JF-909: an install opens its H2 file with a 64 MB page cache. H2 2.5.252 defaults to 16 MB whatever
 * the heap, and on a 1.49 GB database the queries that scan many rows ran about twice as fast at 64 MB.
 * The suite runs H2 in memory, which has no page cache, so each test opens a temporary file database
 * with the URL {@code conf/application.conf} gives the profile.
 */
class H2PageCacheTest extends UnitTest {

    @TempDir Path tmp;

    @ParameterizedTest
    @ValueSource(strings = {ShippedDbUrl.PROD, ShippedDbUrl.DEV})
    void aStartedInstallOpensItsDatabaseWithASixtyFourMegabyteCache(String profile) throws Exception {
        try (var c = open(ShippedDbUrl.under(tmp, ShippedDbUrl.forProfile(profile)))) {
            assertEquals("64", cacheMaxMegabytes(c));
        }
    }

    @Test
    void withoutTheSettingH2OpensTheFileAtItsSixteenMegabyteDefault() throws Exception {
        // The control: proves the reading above comes from the URL's setting, not from H2's default.
        try (var c = open(ShippedDbUrl.withoutCacheSize(ShippedDbUrl.under(tmp, ShippedDbUrl.forProfile(ShippedDbUrl.PROD))))) {
            assertEquals("16", cacheMaxMegabytes(c));
        }
    }

    @Test
    void aToolOpeningTheFileWithoutTheSettingKeepsTheSixtyFourMegabyteCache() throws Exception {
        // jclaw.sh reset, H2Maintenance and the upgrade rehearsal open the file with URLs of their own, none
        // naming CACHE_SIZE. A URL that names it runs SET CACHE_SIZE on the whole database, live app included.
        var shipped = ShippedDbUrl.under(tmp, ShippedDbUrl.forProfile(ShippedDbUrl.PROD));
        var tool = ShippedDbUrl.withoutCacheSize(shipped);
        try (var app = open(shipped); var attached = open(tool)) {
            assertEquals("64", cacheMaxMegabytes(attached));
            assertEquals("64", cacheMaxMegabytes(app));
        }
        // H2 stores the value in the file, so an offline tool opening it later gets the same cache.
        try (var offline = open(tool)) {
            assertEquals("64", cacheMaxMegabytes(offline));
        }
    }

    private static String cacheMaxMegabytes(Connection c) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'info.CACHE_MAX_SIZE'");
             var rs = s.executeQuery()) {
            assertTrue(rs.next(), "H2 reported no info.CACHE_MAX_SIZE");
            return rs.getString(1);
        }
    }

    private static Connection open(String url) throws SQLException {
        return DriverManager.getConnection(url, "", "");
    }
}
