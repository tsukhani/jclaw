import agents.SkillLoader;
import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.SkillSecret;
import okhttp3.HttpUrl;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http.Response;
import play.test.FunctionalTest;
import services.AgentService;
import services.CredentialMask;
import services.EventLogger;
import services.SkillSecrets;
import services.Tx;
import services.secrets.CookieJar;
import services.secrets.SecretGrant;
import services.secrets.SecretGrants;
import utils.AppClock;
import utils.GsonHolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * JF-376: the secrets proxy keeps a skill's cookie jar for the jar's hosts. A command given the jar gets its cookies
 * on each request to them, each {@code Set-Cookie} they send it is stored in the jar, and the jar's values in their
 * answers reach it masked; another command's {@code Set-Cookie} from them is discarded, and no command gets one. The
 * jar's values are masked in tool results from the moment they are stored, and the Secrets panel is told what each
 * update did and which cookies expired, never a value.
 */
class CookieJarProxyTest extends FunctionalTest {

    private static final String JAR = "BOOKS_COOKIES";
    private static final String SESSION = "fake-session-jf376-Qm4Rt8Vx2Lp6";
    private static final String RENEWED = "fake-renewed-jf376-Hk3Wn7Bz1Dc5";
    private static final String OTHER_KEY = "fake-other-key-jf376-Ys9Ue2Ga4";
    private static final String BOOKS_MD = """
            ---
            name: books
            description: test skill
            ---
            # books

            ```secrets
            jar BOOKS_COOKIES=secret-stub.test   # The site's sign-in cookies
            ```
            """;
    private static final String OTHER_MD = """
            ---
            name: other
            description: test skill
            ---
            # other

            ```secrets
            OTHER_KEY=other-stub.test   # A key for the other host
            ```
            """;
    /** A skill that declares the books skill's jar and holds no secret of its own. */
    private static final String READER_MD = """
            ---
            name: reader
            description: test skill
            ---
            # reader

            ```secrets
            jar BOOKS_COOKIES=secret-stub.test   # The site's sign-in cookies, kept by the books skill
            ```
            """;

    private Long agentId;
    private String agentName;
    private Instant started;
    private SecretProxyFixture stub;
    private volatile List<String> setCookies = List.of();
    private volatile String echo = "";

    @BeforeEach
    void seed() throws Exception {
        started = AppClock.now().truncatedTo(ChronoUnit.MILLIS);
        AuthFixture.seedAdminPassword("changeme");
        agentName = "jf376-" + UUID.randomUUID().toString().substring(0, 8);
        agentId = Tx.run(() -> AgentService.create(agentName, "openrouter", "gpt-4.1").id);
        writeSkill("books", BOOKS_MD);
        writeSkill("other", OTHER_MD);
        stub = new SecretProxyFixture();
        stub.replyToEveryOtherPath(r -> new SecretProxyFixture.Reply(200, echo.isEmpty() ? Map.of("X-Answer", "kept")
                : Map.of("X-Answer", "kept", "X-Echo", echo), (echo.isEmpty() ? "ok" : "you sent " + echo)
                .getBytes(StandardCharsets.UTF_8), Map.of("Set-Cookie", setCookies)));
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
        assertIsOk(put("other", "OTHER_KEY", "{\"value\":\"" + OTHER_KEY + "\",\"hosts\":[\"" + other() + "\"]}"));
    }

    @AfterEach
    void cleanUp() {
        stub.close();
        clearCookies();
        Tx.run(() -> {
            Agent agent = Agent.findById(agentId);
            if (agent != null) AgentService.delete(agent);
            return null;
        });
        CredentialMask.invalidate();
    }

    private void writeSkill(String skill, String md) throws Exception {
        var dir = AgentService.workspacePath(agentName).resolve("skills/" + skill);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), md);
        SkillLoader.clearCache();
    }

    private String bound() {
        return SecretProxyFixture.BOUND + ":" + stub.port();
    }

    private String other() {
        return SecretProxyFixture.OTHER + ":" + stub.port();
    }

    private Response put(String skill, String secret, String json) {
        return PUT("/api/agents/" + agentId + "/skills/" + skill + "/secrets/" + secret, "application/json", json);
    }

    /** The jar as a cookie-export extension saves it: a session cookie for every path, and one for /library/ alone. */
    private String exported() {
        return """
                [{"name":"sess","value":"%s","domain":"secret-stub.test","hostOnly":true,"path":"/","secure":true,
                  "httpOnly":true,"session":true},
                 {"name":"pref","value":"fake-pref-jf376","domain":"secret-stub.test","hostOnly":true,
                  "path":"/library/","session":true}]""".formatted(SESSION);
    }

    private void storeJar() {
        assertIsOk(put("books", JAR, "{\"value\":" + quoted(exported()) + ",\"hosts\":[\"" + bound() + "\"]}"));
    }

    private static String quoted(String text) {
        return GsonHolder.GSON.toJson(text);
    }

    @MustBeClosed
    private SecretGrant running(String command) {
        return runningIn(command, AgentService.workspacePath(agentName));
    }

    @MustBeClosed
    @SuppressWarnings("MustBeClosed") // opened in a fresh transaction and returned for the test to close
    private SecretGrant runningIn(String command, Path workdir) {
        var grant = Tx.run(() -> SecretGrants.callWithUpstreamForTest(stub.upstream(), () -> SecretGrants
                .forCommand(Agent.findById(agentId), command, workdir, false)));
        assertNotNull(grant, "the fixture must give the command a secret, or the test proves nothing");
        return grant;
    }

    @MustBeClosed
    @SuppressWarnings("MustBeClosed") // opened in a fresh transaction and returned for the test to close
    private SecretGrant running(String command, Runnable read, Runnable store) {
        var grant = Tx.run(() -> SecretGrants.callWithJarFaultsForTest(read, store, () -> SecretGrants
                .callWithUpstreamForTest(stub.upstream(), () -> SecretGrants.forCommand(Agent.findById(agentId), command,
                        AgentService.workspacePath(agentName), false))));
        assertNotNull(grant, "the fixture must give the command a secret, or the test proves nothing");
        return grant;
    }

    /**
     * What the command gets for a GET of {@code path} on {@code host} sending {@code cookie} as its own, and the
     * {@code Cookie} header the host received: "status [set-cookies] x-answer body | received".
     */
    private String get(SecretGrant grant, String host, String path, String cookie) throws Exception {
        var request = new Request.Builder().url("https://" + host + ":" + stub.port() + path);
        if (cookie != null) request.header("Cookie", cookie);
        try (var response = SecretProxyFixture.through(grant).newCall(request.build()).execute()) {
            var answer = response.code() + " " + response.headers("Set-Cookie") + " " + response.header("X-Answer") + " "
                    + response.body().string();
            return answer + " | " + stub.received.getLast().header("Cookie");
        }
    }

    private String get(SecretGrant grant, String host, String path) throws Exception {
        return get(grant, host, path, null);
    }

    private CookieJar stored() {
        return Tx.run(() -> SkillSecrets.jarOf(Agent.findById(agentId), "books", JAR));
    }

    /** A jar cookie as the panel's route lists it, set on {@code secret-stub.test} alone with no expiry. */
    private static String cookie(String name, String path, String change) {
        return "{\"name\":\"" + name + "\",\"domain\":\"secret-stub.test\",\"hostOnly\":true,\"guessed\":false,"
                + "\"path\":\"" + path + "\",\"expiresAt\":null,\"change\":" + change + "}";
    }

    /** The jar's last update as listed, without its time, which must fall within this test; "null" before any. */
    private String lastUpdate() {
        var update = listed().get("lastUpdate");
        if (update.isJsonNull()) return "null";
        var o = update.getAsJsonObject().deepCopy();
        var at = Instant.parse(o.remove("at").getAsString());
        assertFalse(at.isBefore(started) || at.isAfter(AppClock.now()), "stored while the test ran: " + at);
        return o.toString();
    }

    private JsonObject listed() {
        var body = JsonParser.parseString(getContent(GET("/api/agents/" + agentId + "/skills/books/secrets")))
                .getAsJsonObject();
        for (var e : body.getAsJsonArray("secrets")) {
            if (e.getAsJsonObject().get("name").getAsString().equals(JAR)) return e.getAsJsonObject();
        }
        throw new AssertionError("the jar is not listed");
    }

    @Test
    void aCommandGivenTheJarSendsTheCookiesEachPathMatchesToTheJarsHostAndNoneToAnother() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            assertEquals(List.of(JAR), grant.names());
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
            assertEquals("200 [] kept ok | pref=fake-pref-jf376; sess=" + SESSION,
                    get(grant, SecretProxyFixture.BOUND, "/library/view/1"));
            assertEquals("200 [] kept ok | sess=" + SESSION + "; mine=fake-own-jf376",
                    get(grant, SecretProxyFixture.BOUND, "/profile", "mine=fake-own-jf376"));
            assertEquals("200 [] kept ok | null", get(grant, SecretProxyFixture.OTHER, "/library/view/1"));
            assertEquals("200 [] kept ok | mine=fake-own-jf376",
                    get(grant, SecretProxyFixture.OTHER, "/profile", "mine=fake-own-jf376"));
        }
    }

    @Test
    void everySetCookieTheJarsHostSendsIsStoredAndKeptFromTheCommand() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookies = List.of("sess=" + RENEWED + "; Path=/; Secure; HttpOnly", "fresh=fake-fresh-jf376; Path=/",
                    "pref=; Path=/library/; Max-Age=0");
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
            setCookies = List.of();
            assertEquals("200 [] kept ok | sess=" + RENEWED + "; fresh=fake-fresh-jf376",
                    get(grant, SecretProxyFixture.BOUND, "/library/view/1"), "changed, added and deleted");

            setCookies = List.of("fresh=gone; Path=/; Expires=Thu, 01 Jan 1970 00:00:00 GMT");
            assertEquals("200 [] kept ok | sess=" + RENEWED + "; fresh=fake-fresh-jf376",
                    get(grant, SecretProxyFixture.BOUND, "/profile"));
            setCookies = List.of();
            assertEquals("200 [] kept ok | sess=" + RENEWED, get(grant, SecretProxyFixture.BOUND, "/profile"),
                    "expired");
        }
        assertEquals("sess=" + RENEWED, stored().header(HttpUrl.get("https://" + bound() + "/"),
                AppClock.now()));
        assertEquals("[" + cookie("sess", "/", "\"changed\"") + "]", listed().get("cookies").toString());
        assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":1,\"added\":0,\"removed\":[{\"name\":\"pref\","
                + "\"domain\":\"secret-stub.test\",\"hostOnly\":true,\"path\":\"/library/\"}]}", lastUpdate(),
                "fresh was added and deleted in the one update, so it counts as neither");
        assertFalse(listed().get("renewedAt").isJsonNull(), "the proxy's write is recorded");
    }

    @Test
    void aCommandNotGivenTheJarSendsNoneOfItsCookiesAndItsHostsSetCookieIsDiscardedLeavingTheJarUnchanged()
            throws Exception {
        storeJar();
        var before = stored();
        try (var grant = running("curl -H \"X-Api-Key: $OTHER_KEY\" https://other-stub.test/v1")) {
            assertEquals(List.of("OTHER_KEY"), grant.names());
            setCookies = List.of("groot_sessionid=fake-anonymous-jf376; Path=/; Secure; HttpOnly",
                    "sess=" + RENEWED + "; Path=/; Secure");
            assertEquals("200 [] kept ok | mine=fake-own-jf376",
                    get(grant, SecretProxyFixture.BOUND, "/profile", "mine=fake-own-jf376"));
        }
        assertEquals(before, stored(), "the jar is unchanged");
        assertTrue(listed().get("renewedAt").isJsonNull(), "the proxy wrote nothing");
        try (var grant = running("bash skills/books/fetch.sh")) {
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
    }

    /** {@code text} with each distinct placeholder written as {@code <secret N>}, numbered as they first appear. */
    private static String numbered(String text) {
        var seen = new ArrayList<String>();
        var matcher = Pattern.compile("jclaw-secret-[a-z2-7]{32}").matcher(text);
        var out = new StringBuilder();
        while (matcher.find()) {
            if (!seen.contains(matcher.group())) seen.add(matcher.group());
            matcher.appendReplacement(out, "<secret " + (seen.indexOf(matcher.group()) + 1) + ">");
        }
        return matcher.appendTail(out).toString();
    }

    /** The {@code X-Echo} header and the body a GET of {@code path} on the jar's host gets back. */
    private String echoed(SecretGrant grant, String path) throws Exception {
        try (var response = SecretProxyFixture.through(grant).newCall(new Request.Builder()
                .url("https://" + bound() + path).build()).execute()) {
            return response.header("X-Echo") + " | " + response.body().string();
        }
    }

    @Test
    void aJarCookieItsHostEchoesReachesTheCommandGivenTheJarMaskedAndGoesBackOnlyToTheJarsHosts() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            echo = "sess=" + SESSION + " pref=fake-pref-jf376";
            var seen = echoed(grant, "/profile");
            assertEquals("sess=<secret 1> pref=<secret 2> | you sent sess=<secret 1> pref=<secret 2>", numbered(seen));

            var standIn = seen.substring(seen.indexOf("jclaw-secret-"), seen.indexOf("jclaw-secret-") + 45);
            echo = "";
            try (var response = SecretProxyFixture.through(grant).newCall(new Request.Builder()
                    .url("https://" + bound() + "/csrf").header("X-Csrf", standIn).build()).execute()) {
                assertEquals(200, response.code());
            }
            assertEquals(SESSION, stub.received.getLast().header("X-Csrf"), "the stand-in goes back as the value");
            try (var response = SecretProxyFixture.through(grant).newCall(new Request.Builder()
                    .url("https://" + other() + "/csrf").header("X-Csrf", standIn).build()).execute()) {
                assertEquals("403 JClaw refused this request: secret " + JAR + " may be sent only to " + bound()
                        + ", not to " + other() + ".\n", response.code() + " " + response.body().string());
            }
        }
    }

    @Test
    void aJarCookieStandInStopsGoingBackOnceTheCommandLosesTheJar() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            echo = SESSION;
            var seen = echoed(grant, "/profile");
            var standIn = seen.substring(seen.indexOf("jclaw-secret-"), seen.indexOf("jclaw-secret-") + 45);
            echo = "";
            assertIsOk(put("books", JAR, "{\"hosts\":[\"" + bound() + "\",\"api.example.com\"]}"));
            try (var response = SecretProxyFixture.through(grant).newCall(new Request.Builder()
                    .url("https://" + bound() + "/csrf").header("X-Csrf", standIn).build()).execute()) {
                assertEquals("403 JClaw refused this request: secret " + JAR + " is no longer given to this command:"
                        + " what gave it changed after the command started, or could not be re-checked.\n",
                        response.code() + " " + response.body().string());
            }
        }
    }

    @Test
    void aJarValueOfEightCharactersIsMaskedAndOneOfSevenIsLeftAlone() throws Exception {
        assertIsOk(put("books", JAR, "{\"value\":" + quoted("{\"a\":\"short77\",\"b\":\"longer88\"}")
                + ",\"hosts\":[\"" + bound() + "\"]}"));
        try (var grant = running("bash skills/books/fetch.sh")) {
            echo = "a=short77 b=longer88";
            assertEquals("a=short77 b=<secret 1> | you sent a=short77 b=<secret 1>", numbered(echoed(grant, "/profile")));
        }
    }

    @Test
    void aCookieTheJarsHostSetsIsMaskedInTheAnswerThatSetsIt() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookies = List.of("sess=" + RENEWED + "; Path=/; Secure");
            echo = "new " + RENEWED + " old " + SESSION;
            assertEquals("new <secret 1> old <secret 2> | you sent new <secret 1> old <secret 2>",
                    numbered(echoed(grant, "/profile")));
        }
    }

    @Test
    void aHostNoJarIsKeptForPassesItsSetCookieToTheCommand() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookies = List.of("theirs=fake-theirs-jf376; Path=/");
            assertEquals("200 [theirs=fake-theirs-jf376; Path=/] kept ok | null",
                    get(grant, SecretProxyFixture.OTHER, "/profile"));
        }
        assertEquals(List.of("pref", "sess"), stored().listed().stream().map(CookieJar.Listed::name).toList());
    }

    @Test
    void anAgentWithNoJarPassesEverySetCookieAndAddsNoCookie() throws Exception {
        try (var grant = running("bash skills/books/fetch.sh $OTHER_KEY")) {
            setCookies = List.of("sess=" + RENEWED + "; Path=/");
            assertEquals("200 [sess=" + RENEWED + "; Path=/] kept ok | null",
                    get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
    }

    /** The whole listing the Secrets panel reads for a jar, before it is stored and after, nulls included. */
    @Test
    void thePanelsListingShowsADeclaredJarAsMissingUntilItIsStoredAndThenEveryFieldOfTheJarButItsValues() {
        var secretsOf = "/api/agents/" + agentId + "/skills/books/secrets";
        var before = JsonParser.parseString(getContent(GET(secretsOf))).getAsJsonObject();
        assertEquals("[] [\"BOOKS_COOKIES\"]", before.get("secrets") + " " + before.get("missing"));
        var declared = "{\"name\":\"BOOKS_COOKIES\",\"description\":\"The site's sign-in cookies\","
                + "\"exampleHosts\":[\"secret-stub.test\"],\"optional\":false,\"set\":%s,\"setIn\":%s,\"setInState\":null,"
                + "\"filledBySignIn\":false,\"renewed\":false,\"suggested\":null,\"unreadableSuggestion\":null,\"jar\":true}";
        assertEquals("[" + declared.formatted("false", "null") + "]", before.get("expected").toString());

        storeJar();
        var after = JsonParser.parseString(getContent(GET(secretsOf))).getAsJsonObject();
        assertEquals("[" + declared.formatted("true", "\"books\"") + "] []", after.get("expected") + " " + after.get("missing"));
        var jar = listed().deepCopy();
        var setAt = Instant.parse(jar.remove("setAt").getAsString());
        assertFalse(setAt.isBefore(started) || setAt.isAfter(AppClock.now()), "set while the test ran: " + setAt);
        assertEquals("{\"name\":\"BOOKS_COOKIES\",\"hosts\":[\"" + bound() + "\"],\"hasValue\":true,\"capture\":null,"
                + "\"renewedAt\":null,\"jar\":true,\"cookies\":[" + cookie("pref", "/library/", "null") + ","
                + cookie("sess", "/", "null") + "],\"lastUpdate\":null,\"expired\":[]}", jar.toString());
    }

    @Test
    void anExportedListIsStoredAndListedByNameNeverByValue() {
        var saved = JsonParser.parseString(getContent(put("books", JAR,
                "{\"value\":" + quoted(exported()) + ",\"hosts\":[\"" + bound() + "\"]}"))).getAsJsonObject();
        assertEquals("BOOKS_COOKIES [\"" + bound() + "\"] true true null null", saved.get("name").getAsString() + " "
                + saved.get("hosts") + " " + saved.get("hasValue") + " " + saved.get("jar") + " " + saved.get("capture")
                + " " + saved.get("renewedAt"));
        var cookies = "[" + cookie("pref", "/library/", "null") + "," + cookie("sess", "/", "null") + "]";
        assertEquals(cookies, saved.get("cookies").toString());
        assertEquals(cookies, listed().get("cookies").toString());
        assertEquals("null []", saved.get("lastUpdate") + " " + saved.get("expired"));
        assertFalse(getContent(GET("/api/agents/" + agentId + "/skills/books/secrets")).contains(SESSION),
                "the list carries no value");
    }

    @Test
    void aMapOfNamesToValuesIsStoredForTheJarsHosts() throws Exception {
        assertIsOk(put("books", JAR, "{\"value\":" + quoted("{\"sess\":\"" + SESSION + "\",\"lang\":\"fake-lang-jf376\"}")
                + ",\"hosts\":[\"" + bound() + "\"]}"));
        assertEquals("[" + cookie("lang", "/", "null").replace("\"guessed\":false", "\"guessed\":true") + ","
                + cookie("sess", "/", "null").replace("\"guessed\":false", "\"guessed\":true") + "]",
                listed().get("cookies").toString());
        try (var grant = running("bash skills/books/fetch.sh")) {
            assertEquals("200 [] kept ok | sess=" + SESSION + "; lang=fake-lang-jf376",
                    get(grant, SecretProxyFixture.BOUND, "/library/view/1"));
        }
    }

    @Test
    void aJarsCookieIsMaskedInAToolResultFromTheMomentItIsStored() throws Exception {
        storeJar();
        assertEquals("token [masked: BOOKS_COOKIES sess]", CredentialMask.mask("token " + SESSION));
        assertEquals("token " + RENEWED, CredentialMask.mask("token " + RENEWED), "not yet stored");
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookies = List.of("sess=" + RENEWED + "; Path=/; Secure");
            get(grant, SecretProxyFixture.BOUND, "/profile");
            assertEquals("token [masked: BOOKS_COOKIES sess]", CredentialMask.mask("token " + RENEWED),
                    "masked once the answer reached the command");
        }
    }

    @Test
    void editingTheSkillMdChangesNothingTheProxyDoes() throws Exception {
        storeJar();
        writeSkill("books", BOOKS_MD.replace("jar BOOKS_COOKIES=secret-stub.test", "OTHER_NAME=example.com"));
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookies = List.of("sess=" + RENEWED + "; Path=/; Secure");
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
            setCookies = List.of();
            assertEquals("200 [] kept ok | sess=" + RENEWED, get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
    }

    @Test
    void newCookiesKeepTheJarForARunningCommandAndNewHostsStopIt() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            assertIsOk(put("books", JAR, "{\"value\":" + quoted("{\"sess\":\"" + RENEWED + "\"}") + ",\"hosts\":[\""
                    + bound() + "\"]}"));
            assertEquals(List.of(JAR), grant.names(), "a new paste keeps it");
            assertEquals("200 [] kept ok | sess=" + RENEWED, get(grant, SecretProxyFixture.BOUND, "/profile"));

            assertIsOk(put("books", JAR, "{\"hosts\":[\"" + bound() + "\",\"api.example.com\"]}"));
            assertEquals(List.of(), grant.names(), "new hosts stop it");
            setCookies = List.of("sess=" + SESSION + "; Path=/; Secure");
            assertEquals("200 [] kept ok | null", get(grant, SecretProxyFixture.BOUND, "/profile"),
                    "stopped: sends none, and its host's cookies are discarded");
        }
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookies = List.of();
            assertEquals("200 [] kept ok | sess=" + RENEWED, get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
    }

    @Test
    void aJarReadThatFailsSendsNothing() {
        storeJar();
        var events = EventLogger.captureMatchingForTest(e -> agentName.equals(e.agentId()), seen -> {
            try (var grant = running("bash skills/books/fetch.sh", () -> {
                throw new IllegalStateException("fake jar read failure");
            }, () -> { })) {
                int sent = stub.received.size();
                try (var response = SecretProxyFixture.through(grant).newCall(new Request.Builder()
                        .url("https://" + bound() + "/profile").build()).execute()) {
                    assertEquals("502 JClaw could not check this request's secrets; try again.\n",
                            response.code() + " " + response.body().string());
                }
                assertEquals(sent, stub.received.size(), "the request was not sent");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals(List.of("WARN Secrets proxy: could not read the cookie jars for a request to "
                        + SecretProxyFixture.BOUND + ", so it was not sent: IllegalStateException"),
                events.stream().filter(e -> e.message().startsWith("Secrets proxy:"))
                        .map(e -> e.level() + " " + e.message()).toList());
    }

    @Test
    void aStoreThatFailsStillKeepsTheSetCookieFromTheCommandAndSaysWhy() {
        storeJar();
        var events = EventLogger.captureMatchingForTest(e -> agentName.equals(e.agentId()), seen -> {
            try (var grant = running("bash skills/books/fetch.sh", () -> { }, () -> {
                throw new IllegalStateException("fake store failure " + RENEWED);
            })) {
                setCookies = List.of("sess=" + RENEWED + "; Path=/; Secure");
                assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals(List.of("WARN Secrets proxy: could not store the cookies " + SecretProxyFixture.BOUND
                        + " sent in cookie jar " + JAR + " of skill books: IllegalStateException"),
                events.stream().filter(e -> e.message().startsWith("Secrets proxy:"))
                        .map(e -> e.level() + " " + e.message()).toList());
        assertEquals(List.of("pref", "sess"), stored().listed().stream().map(CookieJar.Listed::name).toList());
        assertEquals("sess=" + SESSION, stored().header(HttpUrl.get("https://" + bound() + "/"),
                AppClock.now()));
    }

    @Test
    void aSkillDeclaringAJarStoresItAsOneWithoutBeingTold() {
        assertEquals("true", JsonParser.parseString(getContent(put("books", JAR, "{\"value\":" + quoted(exported())
                + ",\"hosts\":[\"" + bound() + "\"]}"))).getAsJsonObject().get("jar").toString());
        assertEquals("false", JsonParser.parseString(getContent(put("books", "PLAIN_KEY",
                "{\"value\":\"fake-plain-jf376\",\"hosts\":[\"" + bound() + "\"]}"))).getAsJsonObject().get("jar")
                .toString());
        assertEquals("[{\"name\":\"plain\",\"domain\":\"api.example.com\",\"hostOnly\":true,\"guessed\":true,"
                + "\"path\":\"/\",\"expiresAt\":null,\"change\":null}]",
                JsonParser.parseString(getContent(put("books", "TOLD_JAR", "{\"jar\":true,\"value\":"
                        + quoted("{\"plain\":\"fake-told-jf376\"}") + ",\"hosts\":[\"api.example.com\"]}")))
                        .getAsJsonObject().get("cookies").toString());
    }

    @Test
    void aJarIsRefusedWhatItCannotKeep() {
        assertEquals("A new cookie jar needs an export: paste it, choose the file or drop it on the form.",
                refusal(put("books", JAR,
                "{\"hosts\":[\"" + bound() + "\"]}")));
        assertEquals("'" + bound() + "/v1' names a path: a cookie jar's hosts take none, since each cookie's own Path"
                + " says where it goes.", refusal(put("books", JAR, "{\"value\":" + quoted(exported())
                + ",\"hosts\":[\"" + bound() + "/v1\"]}")));
        assertEquals("A cookie jar has no capture rule: the secrets proxy keeps its cookies from each Set-Cookie its"
                + " hosts send.", refusal(put("books", JAR, "{\"value\":" + quoted(exported()) + ",\"hosts\":[\""
                + bound() + "\"],\"capture\":{\"method\":\"POST\",\"path\":\"/v1/sessions\",\"from\":\"json\","
                + "\"field\":\"session\",\"credential\":\"OTHER_KEY\",\"credentialIn\":\"form password\"}}")));
        assertEquals("'jar' must be true or false.", refusal(put("books", JAR, "{\"jar\":\"yes\",\"value\":\"x\","
                + "\"hosts\":[\"" + bound() + "\"]}")));
        assertEquals("OTHER_KEY is a plain secret: delete it first to store a cookie jar under that name.",
                refusal(put("other", "OTHER_KEY", "{\"jar\":true,\"value\":" + quoted(exported()) + ",\"hosts\":[\""
                        + other() + "\"]}")));

        storeJar();
        assertEquals("BOOKS_COOKIES is a cookie jar: delete it first to store a plain secret under that name.",
                refusal(put("books", JAR, "{\"jar\":false,\"value\":\"" + SESSION + "\",\"hosts\":[\"" + bound()
                        + "\"]}")));
        assertEquals("Cookie jar BOOKS_COOKIES of skill 'books' is already kept for " + bound() + ": a host's cookies"
                + " are kept in one jar on an agent.", refusal(put("other", "OTHER_JAR", "{\"jar\":true,\"value\":"
                + quoted(exported()) + ",\"hosts\":[\"" + bound() + "\"]}")));
        assertEquals("The export holds no cookie that has not expired.", refusal(put("books", JAR,
                "{\"value\":\"[]\",\"hosts\":[\"" + bound() + "\"]}")));
        assertEquals("sess=" + SESSION, stored().header(HttpUrl.get("https://" + bound() + "/"),
                AppClock.now()), "a refused paste keeps the stored jar");
    }

    private static String refusal(Response response) {
        assertStatus(400, response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString();
    }

    private void setCookie(SecretGrant grant, String host, String... cookies) throws Exception {
        setCookies = List.of(cookies);
        assertEquals("200 [] kept ok", get(grant, host, "/profile").replaceFirst(" \\| .*", ""));
        setCookies = List.of();
    }

    @Test
    void oneCommandsSetCookiesMakeOneUpdateFromEveryHostAndTheNextCommandStartsAnother() throws Exception {
        assertIsOk(put("books", JAR, "{\"value\":" + quoted(exported()) + ",\"hosts\":[\"" + bound() + "\",\""
                + other() + "\"]}"));
        assertEquals("null", lastUpdate(), "none before the proxy stores a cookie");
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookie(grant, SecretProxyFixture.OTHER, "theirs=fake-theirs-jf376; Path=/");
            setCookie(grant, SecretProxyFixture.BOUND, "sess=" + RENEWED + "; Path=/; Secure");
            setCookie(grant, SecretProxyFixture.OTHER, "theirs=fake-theirs-2-jf376; Path=/");
        }
        assertEquals("{\"hosts\":[\"" + other() + "\",\"" + bound() + "\"],\"changed\":1,\"added\":1,\"removed\":[]}",
                lastUpdate());
        assertEquals("[" + cookie("pref", "/library/", "null") + "," + cookie("sess", "/", "\"changed\"") + ","
                + cookie("theirs", "/", "\"added\"").replace("secret-stub.test", "other-stub.test") + "]",
                listed().get("cookies").toString());

        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookie(grant, SecretProxyFixture.BOUND, "pref=; Path=/library/; Max-Age=0");
        }
        assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":0,\"added\":0,\"removed\":[{\"name\":\"pref\","
                + "\"domain\":\"secret-stub.test\",\"hostOnly\":true,\"path\":\"/library/\"}]}", lastUpdate());
        assertEquals("[" + cookie("sess", "/", "null") + ","
                + cookie("theirs", "/", "null").replace("secret-stub.test", "other-stub.test") + "]",
                listed().get("cookies").toString(), "the last update's marks went with it");
    }

    @Test
    void commandsGivenTheJarAtOnceShareOneUpdateWhichEndsWhenTheLastCloses() throws Exception {
        storeJar();
        try (var second = running("bash skills/books/fetch.sh")) {
            try (var first = running("bash skills/books/fetch.sh")) {
                setCookie(first, SecretProxyFixture.BOUND, "sess=" + RENEWED + "; Path=/; Secure");
                setCookie(second, SecretProxyFixture.BOUND, "fresh=fake-fresh-jf376; Path=/");
            }
            setCookie(second, SecretProxyFixture.BOUND, "late=fake-late-jf376; Path=/");
            assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":1,\"added\":2,\"removed\":[]}", lastUpdate());
        }
        try (var third = running("bash skills/books/fetch.sh")) {
            setCookie(third, SecretProxyFixture.BOUND, "sess=" + SESSION + "; Path=/; Secure");
        }
        assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":1,\"added\":0,\"removed\":[]}", lastUpdate());
        assertEquals("[" + cookie("fresh", "/", "null") + "," + cookie("late", "/", "null") + ","
                + cookie("pref", "/library/", "null") + "," + cookie("sess", "/", "\"changed\"") + "]",
                listed().get("cookies").toString());
    }

    @Test
    void aPasteDuringACommandStartsANewUpdateAgainstThePastedJar() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookie(grant, SecretProxyFixture.BOUND, "fresh=fake-fresh-jf376; Path=/");
            assertIsOk(put("books", JAR, "{\"value\":" + quoted("{\"sess\":\"" + RENEWED + "\"}") + ",\"hosts\":[\""
                    + bound() + "\"]}"));
            assertEquals("null", lastUpdate(), "a paste clears the last update");
            setCookie(grant, SecretProxyFixture.BOUND, "late=fake-late-jf376; Path=/");
        }
        assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":0,\"added\":1,\"removed\":[]}", lastUpdate());
        assertEquals("[" + cookie("late", "/", "\"added\"") + ","
                + cookie("sess", "/", "null").replace("\"guessed\":false", "\"guessed\":true") + "]",
                listed().get("cookies").toString());
    }

    /** Store {@code export} as the jar's value directly, read as of {@code at}, so it may hold cookies expired since. */
    private void storeAsOf(String export, Instant at) {
        Tx.run(() -> {
            SkillSecret row = SkillSecret.find("agent.id = ?1 AND skillName = ?2 AND name = ?3", agentId,
                    "books", JAR).first();
            row.value = CookieJar.fromPaste(export, List.of(bound()), at).write();
            row.save();
            return null;
        });
    }

    @Test
    void aCookieWhoseExpiryHasPassedIsListedAsExpiredAndWrittenBackOnTheJarsNextWrite() throws Exception {
        storeJar();
        storeAsOf("""
                [{"name":"sess","value":"%s","domain":"secret-stub.test","hostOnly":true,"path":"/","session":true},
                 {"name":"old","value":"fake-old-jf376","domain":"secret-stub.test","hostOnly":true,"path":"/",
                  "expirationDate":1609459200}]""".formatted(SESSION), Instant.parse("2020-06-01T00:00:00Z"));
        var gone = "[{\"name\":\"old\",\"domain\":\"secret-stub.test\",\"hostOnly\":true,\"path\":\"/\","
                + "\"at\":\"2021-01-01T00:00:00Z\"}]";
        assertEquals("[" + cookie("sess", "/", "null") + "]", listed().get("cookies").toString());
        assertEquals(gone, listed().get("expired").toString());
        assertEquals(List.of("old", "sess"), stored().listed().stream().map(CookieJar.Listed::name).toList(),
                "listing writes nothing");

        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookie(grant, SecretProxyFixture.BOUND, "fresh=fake-fresh-jf376; Path=/");
        }
        assertEquals(List.of("fresh", "sess"), stored().listed().stream().map(CookieJar.Listed::name).toList());
        assertEquals(1, stored().contents().expired().size(), "written back with the update");
        assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":0,\"added\":1,\"removed\":[]}", lastUpdate(),
                "a cookie that expired before the update is no change of it");

        assertIsOk(put("books", JAR, "{\"hosts\":[\"" + bound() + "\",\"api.example.com\"]}"));
        assertEquals("[" + cookie("fresh", "/", "\"added\"") + "," + cookie("sess", "/", "null") + "]",
                listed().get("cookies").toString(), "a hosts-only Replace keeps the marks");
        assertEquals(gone, listed().get("expired").toString());
        assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":0,\"added\":1,\"removed\":[]}", lastUpdate());

        assertIsOk(put("books", JAR, "{\"value\":" + quoted(exported()) + ",\"hosts\":[\"" + bound() + "\"]}"));
        assertEquals("[" + cookie("pref", "/library/", "null") + "," + cookie("sess", "/", "null") + "] [] null",
                listed().get("cookies") + " " + listed().get("expired") + " " + lastUpdate(),
                "a new export clears them all");
    }

    @Test
    void aJarWhoseHostsWouldSendNoneOfItsCookiesIsRefusedAndOneSendingSomeIsKept() {
        var noneSent = "None of the 2 cookies would be sent to " + other() + ": they need secret-stub.test. Add it to"
                + " Hosts and save again.";
        assertEquals(noneSent, refusal(put("books", JAR, "{\"value\":" + quoted(exported()) + ",\"hosts\":[\""
                + other() + "\"]}")));
        assertFalse(Tx.run(() -> SkillSecrets.exists(Agent.findById(agentId), "books", JAR)), "nothing was stored");

        storeJar();
        assertEquals(noneSent, refusal(put("books", JAR, "{\"hosts\":[\"" + other() + "\"]}")),
                "a hosts-only Replace is judged against the jar's own cookies");
        assertEquals("[\"" + bound() + "\"]", listed().get("hosts").toString());

        var partial = """
                [{"name":"sess","value":"%s","domain":"secret-stub.test","hostOnly":true,"path":"/"},
                 {"name":"away","value":"fake-away-jf376","domain":"elsewhere.example.com","hostOnly":true,"path":"/"}]"""
                .formatted(SESSION);
        assertIsOk(put("books", JAR, "{\"value\":" + quoted(partial) + ",\"hosts\":[\"" + bound() + "\"]}"));
        assertEquals(List.of("away", "sess"), stored().listed().stream().map(CookieJar.Listed::name).toList());
    }

    @Test
    void aSkillDeclaringAJarAnotherSkillHoldsGetsItsCookiesAndASkillNotDeclaringItGetsNone() throws Exception {
        writeSkill("reader", READER_MD);
        storeJar();
        try (var grant = running("python3 skills/reader/fetch.py")) {
            assertEquals(List.of(JAR), grant.names());
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
        try (var grant = runningIn("python3 fetch.py", AgentService.workspacePath(agentName).resolve("skills/reader"))) {
            assertEquals(List.of(JAR), grant.names());
            setCookies = List.of("sess=" + RENEWED + "; Path=/; Secure");
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
        assertEquals("sess=" + RENEWED, stored().header(HttpUrl.get("https://" + bound() + "/"),
                AppClock.now()), "a command given the jar through the skill declaring it keeps the jar's session");
        try (var grant = running("bash skills/other/fetch.sh")) {
            assertEquals(List.of("OTHER_KEY"), grant.names());
            setCookies = List.of();
            assertEquals("200 [] kept ok | null", get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
    }

    @Test
    void aRunningCommandSendsTheJarOnlyToTheHostsItWasGivenTheJarFor() throws Exception {
        var both = """
                [{"name":"sess","value":"%s","domain":"secret-stub.test","hostOnly":true,"path":"/"},
                 {"name":"away","value":"fake-away-jf376","domain":"other-stub.test","hostOnly":true,"path":"/"}]"""
                .formatted(SESSION);
        assertIsOk(put("books", JAR, "{\"value\":" + quoted(both) + ",\"hosts\":[\"" + bound() + "\"]}"));
        try (var grant = running("bash skills/books/fetch.sh")) {
            // A host stored for the jar with no reconcile run yet, as between a change's commit and its reconcile.
            Tx.run(() -> {
                SkillSecret row = SkillSecret.find("agent.id = ?1 AND skillName = ?2 AND name = ?3",
                        agentId, "books", JAR).first();
                row.hosts = bound() + "\n" + other();
                row.save();
                return null;
            });
            SkillLoader.clearCache();
            setCookies = List.of("away=fake-away-new-jf376; Path=/");
            assertEquals("200 [] kept ok | null", get(grant, SecretProxyFixture.OTHER, "/profile"));
            setCookies = List.of();
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
        assertEquals("away=fake-away-jf376", stored().header(HttpUrl.get("https://" + other() + "/"),
                AppClock.now()), "the answer from the added host was not stored");
    }

    @Test
    void aJarReadThatFailsStillSendsARequestToAHostNoJarWasKeptForWhenLastRead() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
        try (var grant = running("bash skills/books/fetch.sh", () -> {
            throw new IllegalStateException("fake jar read failure");
        }, () -> { })) {
            setCookies = List.of("theirs=fake-theirs-jf376; Path=/");
            assertEquals("200 [theirs=fake-theirs-jf376; Path=/] kept ok | null",
                    get(grant, SecretProxyFixture.OTHER, "/profile"));
            setCookies = List.of();
            int sent = stub.received.size();
            try (var response = SecretProxyFixture.through(grant).newCall(new Request.Builder()
                    .url("https://" + bound() + "/profile").build()).execute()) {
                assertEquals("502 JClaw could not check this request's secrets; try again.\n",
                        response.code() + " " + response.body().string());
            }
            assertEquals(sent, stub.received.size(), "the request to the jar's host was not sent");
        }
    }

    @Test
    @SuppressWarnings("MustBeClosed") // closed by the store hook, once, as a stopped command's grant is
    void aCommandClosedWhileItsCookieIsStoredLeavesNoUpdateOpenAndTheNextCommandStartsAnother() throws Exception {
        storeJar();
        var stopping = new AtomicReference<SecretGrant>();
        // The command stops after the proxy found it held the jar and before the store joined its update.
        var grant = running("bash skills/books/fetch.sh", () -> { }, () -> {
            var closing = stopping.get();
            if (closing != null) closing.close();
        });
        try {
            stopping.set(grant);
            setCookie(grant, SecretProxyFixture.BOUND, "fresh=fake-fresh-jf376; Path=/");
            assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":0,\"added\":1,\"removed\":[]}",
                    lastUpdate());
            try (var next = running("bash skills/books/fetch.sh")) {
                setCookie(next, SecretProxyFixture.BOUND, "late=fake-late-jf376; Path=/");
            }
            assertEquals("{\"hosts\":[\"" + bound() + "\"],\"changed\":0,\"added\":1,\"removed\":[]}",
                    lastUpdate(), "a new update, against the jar the stopped command left");
            assertEquals("[" + cookie("fresh", "/", "null") + "," + cookie("late", "/", "\"added\"") + ","
                    + cookie("pref", "/library/", "null") + "," + cookie("sess", "/", "null") + "]",
                    listed().get("cookies").toString());
        } finally {
            // Only after the checks: a second close would end the update the first one left open.
            grant.close();
        }
    }

    @Test
    void anAnswerMasksItsOwnJarValuesAndThoseOfTheSixtyFourLastSeenEarlierButNoOlder() throws Exception {
        storeJar();
        try (var grant = running("bash skills/books/fetch.sh")) {
            var rotated = new ArrayList<String>();
            for (int i = 1; i <= 70; i++) {
                rotated.add("fake-rot-" + i + "-jf376");
                setCookie(grant, SecretProxyFixture.BOUND, "rot=" + rotated.getLast() + "; Path=/");
            }
            echo = String.join(" ", rotated);
            // The answer's own are sess, pref and rot 70; rot 6 to 69 are the 64 last seen before it.
            var expected = new StringBuilder();
            for (int i = 1; i <= 70; i++) {
                expected.append(i == 1 ? "" : " ").append(i <= 5 ? rotated.get(i - 1) : "<secret " + (i - 5) + ">");
            }
            assertEquals(expected + " | you sent " + expected, numbered(echoed(grant, "/profile")));
        }
    }

    @Test
    void aJarPasteRunsToAMegabyteAndOneCharacterMoreIsRefused() {
        int max = CookieJar.MAX_EXPORT_CHARS;
        var padded = exported() + " ".repeat(max - exported().length());
        assertIsOk(put("books", JAR, "{\"value\":" + quoted(padded) + ",\"hosts\":[\"" + bound() + "\"]}"));
        assertEquals("The export is longer than 1048576 characters, too long for a cookie export, which is a few"
                + " kilobytes.", refusal(put("books", JAR, "{\"value\":" + quoted(padded + " ") + ",\"hosts\":[\""
                + bound() + "\"]}")));
        assertEquals("The value is longer than 65536 characters.", refusal(put("other", "OTHER_KEY",
                "{\"value\":\"" + "k".repeat(65_537) + "\",\"hosts\":[\"" + other() + "\"]}")),
                "a plain secret keeps its own limit");
    }
}
