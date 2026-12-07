import okhttp3.HttpUrl;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.SkillSecrets;
import services.secrets.CookieJar;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static services.secrets.CookieJar.Change.ADDED;
import static services.secrets.CookieJar.Change.CHANGED;
import static services.secrets.CookieJar.Change.REPLACED;

/**
 * JF-376: a skill's cookie jar as the operator pastes it and as the secrets proxy keeps it: which cookies a request
 * gets, and what each {@code Set-Cookie} changes, as RFC 6265 says, through OkHttp's cookie; and what the Secrets panel
 * is told of it: what an update did, which cookies expired, and when its hosts would send none of them.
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

    private static CookieJar.Listed listed(String name, String domain, boolean hostOnly, String path,
                                           Instant expiresAt, CookieJar.Change change) {
        return new CookieJar.Listed(name, domain, hostOnly, false, path, expiresAt, change);
    }

    private static List<String> names(CookieJar jar) {
        return jar.listed().stream().map(CookieJar.Listed::name).toList();
    }

    @Test
    void anExportedListKeepsEachCookiesDomainPathAndExpiryListedByNameAndLeavesOutOneAlreadyExpired() {
        assertEquals(List.of(
                listed("akaalb", "learning.example.com", true, "/", null, null),
                listed("lib", "example.com", false, "/library/", END_OF_2026, null),
                listed("orm-jwt", "example.com", false, "/", Instant.ofEpochMilli(1_798_675_200_500L), null)),
                exported().listed());
        assertEquals(new CookieJar.Contents(exported().listed(), null, List.of()), exported().contents());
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
        assertEquals(List.of(new CookieJar.Listed("orm-jwt", "api.example.com", true, true, "/", null, null),
                new CookieJar.Listed("orm-jwt", "learning.example.com", true, true, "/", null, null),
                new CookieJar.Listed("sess", "api.example.com", true, true, "/", null, null),
                new CookieJar.Listed("sess", "learning.example.com", true, true, "/", null, null)), jar.listed());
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

    @Test
    void aMapsCopiesForEachHostCountTowardTheHundredAndTheRefusalCountsThem() {
        var twoHosts = List.of("learning.example.com", "api.example.com");
        assertEquals(100, CookieJar.fromPaste(map(50), twoHosts, NOW).size());
        assertEquals("With 2 hosts the jar would hold 102 cookies, more than the 100 it keeps: each cookie the export"
                + " names without a domain is set once for each host.",
                assertThrows(SkillSecrets.Refused.class, () -> CookieJar.fromPaste(map(51), twoHosts, NOW)).reason());
        assertEquals("The export holds more than 100 cookies.", assertThrows(SkillSecrets.Refused.class,
                () -> CookieJar.fromPaste(list(101), twoHosts, NOW)).reason(), "a list's own cookies are not copied");
    }

    /** A list of {@code cookies} host-only cookies on learning.example.com, named c0 onwards. */
    private static String list(int cookies) {
        var out = new StringBuilder("[");
        for (int i = 0; i < cookies; i++) {
            out.append(i == 0 ? "" : ",").append("{\"name\":\"c").append(i)
                    .append("\",\"value\":\"v\",\"domain\":\"learning.example.com\"}");
        }
        return out.append(']').toString();
    }

    private static String map(int cookies) {
        var out = new StringBuilder("{");
        for (int i = 0; i < cookies; i++) out.append(i == 0 ? "" : ",").append("\"c").append(i).append("\":\"v\"");
        return out.append('}').toString();
    }

    @Test
    void aStoredJarReadsBackAsTheSameJarWithItsLastUpdateAndExpiredCookies() {
        var jar = exported();
        assertEquals(jar, CookieJar.read(jar.write()));
        assertEquals(jar.header(BOOK, NOW), CookieJar.read(jar.write()).header(BOOK, NOW));
        var updated = jar.absorb(PROFILE, List.of("akaalb=; Path=/; Max-Age=0", "fresh=fake-fresh-jf376; Path=/"),
                END_OF_2026).recorded(jar, "u1", HOSTS, END_OF_2026);
        assertEquals(1, updated.contents().expired().size(), "lib expired");
        assertEquals(updated, CookieJar.read(updated.write()));
        assertThrows(IllegalStateException.class, () -> CookieJar.read("{\"not\":\"a jar\"}"));
        assertThrows(IllegalStateException.class, () -> CookieJar.read("[]"));
    }

    @Test
    void aNewCookieASiteSetsIsAddedAfterTheOthers() {
        var jar = exported().absorb(PROFILE, List.of("fresh=fake-fresh-jf376; Path=/; Secure"), NOW);
        assertEquals("orm-jwt=" + JWT + "; akaalb=fake-alb-jf376; fresh=fake-fresh-jf376", jar.header(PROFILE, NOW));
        assertEquals(listed("fresh", "learning.example.com", true, "/", null, null), jar.listed().get(1));
    }

    @Test
    void aChangedCookieReplacesTheOneOfItsNameDomainAndPathInItsPlace() {
        var jar = exported().absorb(PROFILE, List.of("orm-jwt=fake-jwt-renewed; Domain=.example.com; Path=/; Secure;"
                + " Expires=Fri, 01 Jan 2027 00:00:00 GMT"), NOW);
        assertEquals("orm-jwt=fake-jwt-renewed; akaalb=fake-alb-jf376", jar.header(PROFILE, NOW));
        assertEquals(listed("orm-jwt", "example.com", false, "/", Instant.parse("2027-01-01T00:00:00Z"), null),
                jar.listed().getLast());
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
        assertEquals(List.of("lib", "orm-jwt"), names(deleted));
        assertEquals(List.of(), deleted.contents().expired(), "a deletion the site sends is no expiry");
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
        assertFalse(names(full).contains("orm-jwt"));
        assertTrue(full.header(PROFILE, NOW).startsWith("akaalb=fake-alb-jf376; c0=v; c1=v"));
    }

    private static final Instant JAN_2027 = Instant.parse("2027-01-01T00:00:00Z");

    @Test
    void aCookieWhoseOwnExpiryHasPassedIsNamedAsExpiredAndNoLongerListed() {
        var jar = exported();
        assertSame(jar, jar.settled(END_OF_2026.minusMillis(1)), "nothing has expired a millisecond before");
        var settled = jar.settled(END_OF_2026);
        assertEquals(List.of(listed("akaalb", "learning.example.com", true, "/", null, null),
                listed("orm-jwt", "example.com", false, "/", Instant.ofEpochMilli(1_798_675_200_500L), null)),
                settled.contents().cookies());
        assertEquals(List.of(new CookieJar.Expired("lib", "example.com", false, "/library/", END_OF_2026)),
                settled.contents().expired());
        assertEquals(List.of(new CookieJar.Expired("lib", "example.com", false, "/library/", END_OF_2026),
                new CookieJar.Expired("orm-jwt", "example.com", false, "/", Instant.ofEpochMilli(1_798_675_200_500L))),
                settled.settled(JAN_2027).contents().expired(), "oldest first");
    }

    @Test
    void fiftyExpiredCookiesAreNamedAndPastFiftyTheOldestGo() {
        assertEquals(50, expiring(50).settled(JAN_2027).contents().expired().size());
        var named = expiring(51).settled(JAN_2027).contents().expired();
        assertEquals(50, named.size());
        assertEquals("c1 c50", named.getFirst().name() + " " + named.getLast().name(), "c0, the oldest, went");
    }

    /** {@code n} cookies, {@code c0} to {@code c<n-1>}, each expiring a second after the one before it. */
    private static CookieJar expiring(int n) {
        var out = new StringBuilder("[");
        for (int i = 0; i < n; i++) {
            out.append(i == 0 ? "" : ",").append("{\"name\":\"c").append(i)
                    .append("\",\"value\":\"v\",\"domain\":\"learning.example.com\",\"expirationDate\":")
                    .append(1_798_675_200L + i).append('}');
        }
        return CookieJar.fromPaste(out.append(']').toString(), HOSTS, NOW);
    }

    @Test
    void aCookieTheSiteSetsAgainLeavesTheExpiredList() {
        var settled = exported().settled(END_OF_2026);
        var again = settled.absorb(BOOK, List.of("lib=fake-lib-again; Domain=example.com; Path=/library/"), END_OF_2026);
        assertEquals(List.of(), again.contents().expired());
        assertEquals("lib=fake-lib-again; orm-jwt=" + JWT + "; akaalb=fake-alb-jf376", again.header(BOOK, END_OF_2026));
        var elsewhere = settled.absorb(BOOK, List.of("lib=fake-lib-again; Domain=example.com; Path=/"), END_OF_2026);
        assertEquals(1, elsewhere.contents().expired().size(), "another path is another cookie");
    }

    @Test
    void anUpdateMarksWhatItChangedAndAddedAndNamesWhatItRemovedAgainstTheJarItFound() {
        var before = exported();
        var after = before.absorb(PROFILE, List.of("orm-jwt=fake-jwt-renewed; Domain=.example.com; Path=/",
                "fresh=fake-fresh-jf376; Path=/", "akaalb=; Path=/; Max-Age=0"), NOW)
                .recorded(before, "u1", HOSTS, NOW);
        assertEquals(new CookieJar.Contents(List.of(
                listed("fresh", "learning.example.com", true, "/", null, ADDED),
                listed("lib", "example.com", false, "/library/", END_OF_2026, null),
                listed("orm-jwt", "example.com", false, "/", null, CHANGED)),
                new CookieJar.Update("u1", NOW, HOSTS, 1, 1,
                        List.of(new CookieJar.Gone("akaalb", "learning.example.com", true, "/"))),
                List.of()), after.contents());
    }

    @Test
    void aCookieSetTwiceCountsOnceAndOneAddedThenDeletedCountsNotAtAll() {
        var before = exported();
        var after = before.absorb(PROFILE, List.of("orm-jwt=one; Domain=.example.com; Path=/",
                "brief=fake-brief-jf376; Path=/"), NOW)
                .absorb(PROFILE, List.of("orm-jwt=two; Domain=.example.com; Path=/", "brief=; Path=/; Max-Age=0"), NOW)
                .recorded(before, "u1", HOSTS, NOW);
        assertEquals(new CookieJar.Update("u1", NOW, HOSTS, 1, 0, List.of()), after.contents().lastUpdate());
    }

    @Test
    void anUpdateThatChangedNothingStillSaysWhenAndFromWhere() {
        var before = exported();
        var after = before.absorb(PROFILE, List.of("akaalb=fake-alb-jf376; Path=/; Secure"), NOW)
                .recorded(before, "u1", List.of("learning.example.com", "api.example.com"), NOW);
        assertEquals(new CookieJar.Update("u1", NOW, List.of("learning.example.com", "api.example.com"), 0, 0,
                List.of()), after.contents().lastUpdate());
        assertTrue(after.listed().stream().allMatch(c -> c.change() == null));
    }

    @Test
    void theSitesOwnCookieInPlaceOfAPastedMapsCopiesCountsOnceAsReplaced() {
        var before = CookieJar.fromPaste("{\"orm-jwt\":\"" + JWT + "\",\"sess\":\"fake-sess-jf376\"}",
                List.of("learning.example.com", "api.example.com"), NOW);
        var after = before.absorb(PROFILE, List.of("orm-jwt=fake-jwt-renewed; Domain=.example.com; Path=/"), NOW)
                .recorded(before, "u1", HOSTS, NOW);
        assertEquals(List.of(listed("orm-jwt", "example.com", false, "/", null, REPLACED),
                new CookieJar.Listed("sess", "api.example.com", true, true, "/", null, null),
                new CookieJar.Listed("sess", "learning.example.com", true, true, "/", null, null)),
                after.contents().cookies());
        assertEquals(new CookieJar.Update("u1", NOW, HOSTS, 1, 0, List.of()), after.contents().lastUpdate());
    }

    @Test
    void aCookieWhoseOwnExpiryPassedDuringTheUpdateIsExpiredNotRemoved() {
        var before = exported();
        var after = before.absorb(PROFILE, List.of("fresh=fake-fresh-jf376; Path=/"), END_OF_2026)
                .recorded(before, "u1", HOSTS, END_OF_2026);
        assertEquals(new CookieJar.Update("u1", END_OF_2026, HOSTS, 0, 1, List.of()), after.contents().lastUpdate());
        assertEquals(List.of(new CookieJar.Expired("lib", "example.com", false, "/library/", END_OF_2026)),
                after.contents().expired());
    }

    @Test
    void aNewUpdateReplacesTheLastOnesMarks() {
        var first = exported();
        var once = first.absorb(PROFILE, List.of("fresh=fake-fresh-jf376; Path=/"), NOW).recorded(first, "u1", HOSTS, NOW);
        var twice = once.absorb(PROFILE, List.of("akaalb=fake-alb-changed; Path=/"), NOW).recorded(once, "u2", HOSTS, NOW);
        assertEquals(List.of(listed("akaalb", "learning.example.com", true, "/", null, CHANGED),
                listed("fresh", "learning.example.com", true, "/", null, null),
                listed("lib", "example.com", false, "/library/", END_OF_2026, null),
                listed("orm-jwt", "example.com", false, "/", Instant.ofEpochMilli(1_798_675_200_500L), null)),
                twice.contents().cookies());
        assertEquals(new CookieJar.Update("u2", NOW, HOSTS, 1, 0, List.of()), twice.contents().lastUpdate());
    }

    private static String noneSent(CookieJar jar, List<String> hosts) {
        return assertThrows(SkillSecrets.Refused.class, () -> jar.refuseIfNoneSent(hosts)).reason();
    }

    @Test
    void hostsThatWouldSendNoneOfTheCookiesAreRefusedNamingTheFewestHostsThatWouldAndHostsSendingSomePass() {
        assertEquals("None of the 3 cookies would be sent to example.org: they need learning.example.com. Add it to"
                + " Hosts and save again.", noneSent(exported(), List.of("example.org")));
        assertEquals("None of the 3 cookies would be sent to www.example.org, example.net and example.org: they need"
                + " learning.example.com. Add it to Hosts and save again.",
                noneSent(exported(), List.of("www.example.org", "example.net", "example.org")));
        exported().refuseIfNoneSent(List.of("example.com"));
        exported().refuseIfNoneSent(List.of("api.example.com", "example.org"));
        exported().refuseIfNoneSent(List.of("learning.example.com:8443"));
    }

    @Test
    void aSingleCookieAndCookiesNoOneHostCoversAreNamedSoAndAJarWithNoneLeftPasses() {
        var one = CookieJar.fromPaste("[{\"name\":\"a\",\"value\":\"x\",\"domain\":\"one.example.com\"}]",
                HOSTS, NOW);
        assertEquals("The cookie would not be sent to learning.example.com: it needs one.example.com. Add it to Hosts"
                + " and save again.", noneSent(one, HOSTS));
        var two = CookieJar.fromPaste("""
                [{"name":"a","value":"x","domain":"one.example.com"},{"name":"b","value":"y","domain":"two.example.com"},
                 {"name":"c","value":"z","domain":".example.com"}]""", HOSTS, NOW);
        assertEquals("None of the 3 cookies would be sent to example.org: they need one.example.com and"
                + " two.example.com. Add them to Hosts and save again.", noneSent(two, List.of("example.org")));
        expiring(2).settled(JAN_2027).refuseIfNoneSent(List.of("example.org"));
    }
}
