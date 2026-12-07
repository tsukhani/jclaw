import okhttp3.HttpUrl;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.SkillSecrets;
import services.secrets.CookieJar;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * JF-376: a skill's cookie jar as the operator pastes it and as the secrets proxy keeps it: which cookies a request
 * gets, and what each {@code Set-Cookie} changes, as RFC 6265 says, through OkHttp's cookie.
 */
class CookieJarTest extends UnitTest {

    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");
    private static final Instant END_OF_2026 = Instant.ofEpochSecond(1_798_675_200L);
    private static final List<String> HOSTS = List.of("learning.example.com");
    private static final HttpUrl BOOK = HttpUrl.get("https://learning.example.com/library/view/1/");
    private static final HttpUrl PROFILE = HttpUrl.get("https://learning.example.com/profile/");
    private static final String JWT = "fake-jwt-jf376-a1b2c3d4e5f6";

    /** A cookie-export extension's list: a domain cookie, a host-only session one, an expired one, one on a path. */
    private static final String EXPORT = """
            [{"name":"orm-jwt","value":"%s","domain":".example.com","hostOnly":false,"path":"/","secure":true,
              "httpOnly":true,"session":false,"expirationDate":1798675200.5,"id":1,"storeId":"0","sameSite":"lax"},
             {"name":"akaalb","value":"fake-alb-jf376","domain":"learning.example.com","hostOnly":true,"path":"/",
              "secure":true,"session":true},
             {"name":"gone","value":"fake-old-jf376","domain":".example.com","path":"/","expirationDate":1700000000},
             {"name":"lib","value":"fake-lib-jf376","domain":".example.com","path":"/library/","expirationDate":1798675200}]
            """.formatted(JWT);

    private static CookieJar exported() {
        return CookieJar.fromPaste(EXPORT, HOSTS, NOW);
    }

    private static String refusal(String paste) {
        return assertThrows(SkillSecrets.Refused.class, () -> CookieJar.fromPaste(paste, HOSTS, NOW)).reason();
    }

    @Test
    void anExportedListKeepsEachCookiesDomainPathAndExpiryAndLeavesOutOneAlreadyExpired() {
        assertEquals(List.of(
                new CookieJar.Listed("orm-jwt", "example.com", "/", Instant.ofEpochMilli(1_798_675_200_500L)),
                new CookieJar.Listed("akaalb", "learning.example.com", "/", null),
                new CookieJar.Listed("lib", "example.com", "/library/", END_OF_2026)), exported().listed());
    }

    @Test
    void aRequestGetsTheCookiesItsHostAndPathMatchLongerPathsFirstThenOldestFirst() {
        assertEquals("lib=fake-lib-jf376; orm-jwt=" + JWT + "; akaalb=fake-alb-jf376", exported().header(BOOK, NOW));
        assertEquals("orm-jwt=" + JWT + "; akaalb=fake-alb-jf376", exported().header(PROFILE, NOW));
    }

    @Test
    void aHostOnlyCookieGoesToItsHostAloneAndADomainCookieToEveryHostUnderIt() {
        assertEquals("orm-jwt=" + JWT, exported().header(HttpUrl.get("https://api.example.com/v1/"), NOW));
        assertNull(exported().header(HttpUrl.get("https://example.org/"), NOW));
    }

    @Test
    void aSecureCookieIsNeverSentOverPlainHttp() {
        assertEquals("lib=fake-lib-jf376", exported().header(HttpUrl.get("http://learning.example.com/library/x"), NOW));
    }

    @Test
    void anExpiredCookieIsNotSentAndASessionCookieIsKept() {
        var jar = exported();
        assertEquals("lib=fake-lib-jf376; orm-jwt=" + JWT + "; akaalb=fake-alb-jf376",
                jar.header(BOOK, END_OF_2026.minusMillis(1)), "every cookie a millisecond before the first expiry");
        assertEquals("orm-jwt=" + JWT + "; akaalb=fake-alb-jf376", jar.header(BOOK, END_OF_2026),
                "lib expires at its second");
        assertEquals("akaalb=fake-alb-jf376", jar.header(BOOK, END_OF_2026.plusMillis(500)));
    }

    @Test
    void aMapOfNamesToValuesSetsEachCookieOnEveryHostOfTheJarAlone() {
        var jar = CookieJar.fromPaste("{\"orm-jwt\":\"" + JWT + "\",\"sess\":\"fake-sess-jf376\"}",
                List.of("learning.example.com", "api.example.com:8443"), NOW);
        assertEquals(List.of(new CookieJar.Listed("orm-jwt", "learning.example.com", "/", null),
                new CookieJar.Listed("orm-jwt", "api.example.com", "/", null),
                new CookieJar.Listed("sess", "learning.example.com", "/", null),
                new CookieJar.Listed("sess", "api.example.com", "/", null)), jar.listed());
        assertEquals("orm-jwt=" + JWT + "; sess=fake-sess-jf376", jar.header(PROFILE, NOW));
        assertEquals("orm-jwt=" + JWT + "; sess=fake-sess-jf376",
                jar.header(HttpUrl.get("https://api.example.com:8443/v2/"), NOW));
        assertNull(jar.header(HttpUrl.get("https://www.example.com/"), NOW));
    }

    @Test
    void aCookieListedTwiceKeepsItsLastValueInItsFirstPlace() {
        var jar = CookieJar.fromPaste("""
                [{"name":"a","value":"one","domain":"learning.example.com","hostOnly":true},
                 {"name":"b","value":"two","domain":"learning.example.com","hostOnly":true},
                 {"name":"a","value":"three","domain":"learning.example.com","hostOnly":true}]""", HOSTS, NOW);
        assertEquals("a=three; b=two", jar.header(PROFILE, NOW));
    }

    @Test
    void aPasteThatIsNoExportIsRefusedWithoutEchoingIt() {
        var notAnExport = "The cookie export is not a list of cookies or a map of names to values: paste the JSON a"
                + " cookie-export extension saves for the site, or one of cookie names to values.";
        assertEquals(notAnExport, refusal("orm-jwt=" + JWT));
        assertEquals(notAnExport, refusal("\"" + JWT + "\""));
        assertEquals("The export holds no cookie that has not expired.", refusal("[]"));
        assertEquals("The export holds no cookie that has not expired.", refusal("{}"));
        assertEquals("The export holds no cookie that has not expired.",
                refusal("[{\"name\":\"gone\",\"value\":\"x\",\"domain\":\".example.com\",\"expirationDate\":1700000000}]"));
        assertEquals("Cookie 1 of the export is not an object with a name and a value.", refusal("[\"" + JWT + "\"]"));
        assertEquals("Cookie 1 of the export has no name.", refusal("[{\"value\":\"" + JWT + "\"}]"));
        assertEquals("Cookie 2 (b) of the export has no value.",
                refusal("[{\"name\":\"a\",\"value\":\"x\"},{\"name\":\"b\"}]"));
        assertEquals("Cookie orm-jwt of the export has no text value.", refusal("{\"orm-jwt\":42}"));
    }

    @Test
    void aCookieNoHeaderCouldCarryIsRefusedByNameAlone() {
        assertEquals("Cookie 1 (a) of the export has a value no Cookie header can carry.",
                refusal("[{\"name\":\"a\",\"value\":\"" + JWT + ";x\",\"domain\":\".example.com\"}]"));
        assertEquals("Cookie 1 (a) of the export has a value no Cookie header can carry.",
                refusal("[{\"name\":\"a\",\"value\":\"" + JWT + "\\r\\nX-Other: 1\",\"domain\":\".example.com\"}]"));
        assertEquals("Cookie a=b of the export has a name no Cookie header can carry.", refusal("{\"a=b\":\"x\"}"));
        assertEquals("Cookie 1 (a) of the export has a domain that is not a host name.",
                refusal("[{\"name\":\"a\",\"value\":\"x\",\"domain\":\"not a host\"}]"));
        assertEquals("Cookie 1 (a) of the export has a path that does not start with /.",
                refusal("[{\"name\":\"a\",\"value\":\"x\",\"domain\":\".example.com\",\"path\":\"library\"}]"));
        assertEquals("Cookie 1 (a) of the export has an expirationDate that is not a number of seconds.",
                refusal("[{\"name\":\"a\",\"value\":\"x\",\"domain\":\".example.com\",\"expirationDate\":\"soon\"}]"));
        assertEquals("Cookie 1 (a) of the export has a secure that is not true or false.",
                refusal("[{\"name\":\"a\",\"value\":\"x\",\"domain\":\".example.com\",\"secure\":\"yes\"}]"));
    }

    @Test
    void aPasteOfOneHundredCookiesIsTakenAndOneMoreIsRefused() {
        assertEquals(100, CookieJar.fromPaste(map(100), HOSTS, NOW).size());
        assertEquals("The export holds more than 100 cookies.", refusal(map(101)));
    }

    private static String map(int cookies) {
        var out = new StringBuilder("{");
        for (int i = 0; i < cookies; i++) out.append(i == 0 ? "" : ",").append("\"c").append(i).append("\":\"v\"");
        return out.append('}').toString();
    }

    @Test
    void aStoredJarReadsBackAsTheSameJar() {
        var jar = exported();
        assertEquals(jar, CookieJar.read(jar.write()));
        assertEquals(jar.header(BOOK, NOW), CookieJar.read(jar.write()).header(BOOK, NOW));
        assertThrows(IllegalStateException.class, () -> CookieJar.read("{\"not\":\"a jar\"}"));
    }

    @Test
    void aNewCookieASiteSetsIsAddedAfterTheOthers() {
        var jar = exported().absorb(PROFILE, List.of("fresh=fake-fresh-jf376; Path=/; Secure"), NOW);
        assertEquals("orm-jwt=" + JWT + "; akaalb=fake-alb-jf376; fresh=fake-fresh-jf376", jar.header(PROFILE, NOW));
        assertEquals(new CookieJar.Listed("fresh", "learning.example.com", "/", null), jar.listed().getLast());
    }

    @Test
    void aChangedCookieReplacesTheOneOfItsNameDomainAndPathInItsPlace() {
        var jar = exported().absorb(PROFILE, List.of("orm-jwt=fake-jwt-renewed; Domain=.example.com; Path=/; Secure;"
                + " Expires=Fri, 01 Jan 2027 00:00:00 GMT"), NOW);
        assertEquals("orm-jwt=fake-jwt-renewed; akaalb=fake-alb-jf376", jar.header(PROFILE, NOW));
        assertEquals(new CookieJar.Listed("orm-jwt", "example.com", "/", Instant.parse("2027-01-01T00:00:00Z")),
                jar.listed().getFirst());
    }

    @Test
    void aCookieOfTheSameNameOnAnotherPathIsAnotherCookie() {
        var jar = exported().absorb(BOOK, List.of("orm-jwt=fake-jwt-book; Path=/library/view/1/; Secure"), NOW);
        assertEquals("orm-jwt=fake-jwt-book; lib=fake-lib-jf376; orm-jwt=" + JWT + "; akaalb=fake-alb-jf376",
                jar.header(BOOK, NOW));
    }

    @Test
    void anExpiryOrADeletionTheSiteSendsRemovesTheCookie() {
        var expired = exported().absorb(PROFILE, List.of(
                "orm-jwt=gone; Domain=example.com; Path=/; Expires=Thu, 01 Jan 1970 00:00:00 GMT"), NOW);
        assertEquals("akaalb=fake-alb-jf376", expired.header(PROFILE, NOW));
        var deleted = exported().absorb(PROFILE, List.of("akaalb=; Path=/; Max-Age=0"), NOW);
        assertEquals("orm-jwt=" + JWT, deleted.header(PROFILE, NOW));
        assertEquals(List.of("orm-jwt", "lib"), deleted.listed().stream().map(CookieJar.Listed::name).toList());
    }

    @Test
    void aCookieForADomainTheHostIsNotUnderIsDropped() {
        var jar = exported();
        assertEquals(jar, jar.absorb(PROFILE, List.of("evil=fake-evil-jf376; Domain=example.org; Path=/",
                "notacookie"), NOW));
    }

    @Test
    void theSitesOwnCookieReplacesOnePastedByNameAlone() {
        var pasted = CookieJar.fromPaste("{\"orm-jwt\":\"" + JWT + "\",\"sess\":\"fake-sess-jf376\"}", HOSTS, NOW);
        var jar = pasted.absorb(PROFILE, List.of("orm-jwt=fake-jwt-renewed; Domain=.example.com; Path=/; Secure"), NOW);
        assertEquals("sess=fake-sess-jf376; orm-jwt=fake-jwt-renewed", jar.header(PROFILE, NOW));
    }

    @Test
    void aCookieLongerThanFourThousandCharactersIsDropped() {
        var fits = "a".repeat(4096 - "big".length());
        assertEquals("big=" + fits, exported().absorb(PROFILE, List.of("big=" + fits + "; Path=/profile/"), NOW)
                .header(PROFILE, NOW).split("; ")[0]);
        var jar = exported();
        assertEquals(jar, jar.absorb(PROFILE, List.of("big=" + fits + "a; Path=/profile/"), NOW));
    }

    @Test
    void pastOneHundredCookiesTheOldestGo() {
        var setCookies = new ArrayList<String>();
        for (int i = 0; i < 98; i++) setCookies.add("c" + i + "=v; Path=/");
        var full = exported().absorb(PROFILE, setCookies, NOW);
        assertEquals(100, full.size(), "the export's three and the 98, less the oldest, orm-jwt");
        assertEquals(List.of("akaalb", "lib", "c0"), full.listed().subList(0, 3).stream().map(CookieJar.Listed::name)
                .toList());
    }
}
