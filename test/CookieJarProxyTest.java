import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.FunctionalTest;
import services.AgentService;
import services.CredentialMask;
import services.EventLogger;
import services.SkillSecrets;
import services.Tx;
import services.secrets.CookieJar;
import services.secrets.SecretGrant;
import services.secrets.SecretGrants;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * JF-376: the secrets proxy keeps a skill's cookie jar for the jar's hosts. A command given the jar gets its cookies
 * on each request to them; every {@code Set-Cookie} they send is stored in the jar and kept from the command, whatever
 * it was given; and the jar's values are masked from the moment they are stored.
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

    private Long agentId;
    private String agentName;
    private SecretProxyFixture stub;
    private volatile List<String> setCookies = List.of();

    @BeforeEach
    void seed() throws Exception {
        AuthFixture.seedAdminPassword("changeme");
        agentName = "jf376-" + UUID.randomUUID().toString().substring(0, 8);
        agentId = Tx.run(() -> AgentService.create(agentName, "openrouter", "gpt-4.1").id);
        writeSkill("books", BOOKS_MD);
        writeSkill("other", OTHER_MD);
        stub = new SecretProxyFixture();
        stub.replyToEveryOtherPath(r -> new SecretProxyFixture.Reply(200, Map.of("X-Answer", "kept"),
                "ok".getBytes(StandardCharsets.UTF_8), Map.of("Set-Cookie", setCookies)));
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
        agents.SkillLoader.clearCache();
    }

    private String bound() {
        return SecretProxyFixture.BOUND + ":" + stub.port();
    }

    private String other() {
        return SecretProxyFixture.OTHER + ":" + stub.port();
    }

    private play.mvc.Http.Response put(String skill, String secret, String json) {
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
        return utils.GsonHolder.GSON.toJson(text);
    }

    @MustBeClosed
    @SuppressWarnings("MustBeClosed") // opened in a fresh transaction and returned for the test to close
    private SecretGrant running(String command) {
        var grant = Tx.run(() -> SecretGrants.callWithUpstreamForTest(stub.upstream(), () -> SecretGrants
                .forCommand(Agent.findById(agentId), command, AgentService.workspacePath(agentName), false)));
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
        assertEquals("sess=" + RENEWED, stored().header(okhttp3.HttpUrl.get("https://" + bound() + "/"),
                utils.AppClock.now()));
        assertEquals("[{\"name\":\"sess\",\"domain\":\"secret-stub.test\",\"path\":\"/\",\"expiresAt\":null}]",
                listed().get("cookies").toString());
        assertFalse(listed().get("renewedAt").isJsonNull(), "the proxy's write is recorded");
    }

    @Test
    void aCommandNotGivenTheJarSendsNoneOfItsCookiesAndItsHostsSetCookieIsStillStored() throws Exception {
        storeJar();
        try (var grant = running("curl -H \"X-Api-Key: $OTHER_KEY\" https://other-stub.test/v1")) {
            assertEquals(List.of("OTHER_KEY"), grant.names());
            setCookies = List.of("sess=" + RENEWED + "; Path=/; Secure");
            assertEquals("200 [] kept ok | mine=fake-own-jf376",
                    get(grant, SecretProxyFixture.BOUND, "/profile", "mine=fake-own-jf376"));
            setCookies = List.of();
            assertEquals("200 [] kept ok | null", get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
        try (var grant = running("bash skills/books/fetch.sh")) {
            assertEquals("200 [] kept ok | sess=" + RENEWED, get(grant, SecretProxyFixture.BOUND, "/profile"));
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
        assertEquals(List.of("sess", "pref"), stored().listed().stream().map(CookieJar.Listed::name).toList());
    }

    @Test
    void anAgentWithNoJarPassesEverySetCookieAndAddsNoCookie() throws Exception {
        try (var grant = running("bash skills/books/fetch.sh $OTHER_KEY")) {
            setCookies = List.of("sess=" + RENEWED + "; Path=/");
            assertEquals("200 [sess=" + RENEWED + "; Path=/] kept ok | null",
                    get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
    }

    @Test
    void anExportedListIsStoredAndListedByNameNeverByValue() {
        var saved = JsonParser.parseString(getContent(put("books", JAR,
                "{\"value\":" + quoted(exported()) + ",\"hosts\":[\"" + bound() + "\"]}"))).getAsJsonObject();
        assertEquals("BOOKS_COOKIES [\"" + bound() + "\"] true true null null", saved.get("name").getAsString() + " "
                + saved.get("hosts") + " " + saved.get("hasValue") + " " + saved.get("jar") + " " + saved.get("capture")
                + " " + saved.get("renewedAt"));
        var cookies = "[{\"name\":\"sess\",\"domain\":\"secret-stub.test\",\"path\":\"/\",\"expiresAt\":null},"
                + "{\"name\":\"pref\",\"domain\":\"secret-stub.test\",\"path\":\"/library/\",\"expiresAt\":null}]";
        assertEquals(cookies, saved.get("cookies").toString());
        assertEquals(cookies, listed().get("cookies").toString());
        assertFalse(getContent(GET("/api/agents/" + agentId + "/skills/books/secrets")).contains(SESSION),
                "the list carries no value");
    }

    @Test
    void aMapOfNamesToValuesIsStoredForTheJarsHosts() throws Exception {
        assertIsOk(put("books", JAR, "{\"value\":" + quoted("{\"sess\":\"" + SESSION + "\",\"lang\":\"fake-lang-jf376\"}")
                + ",\"hosts\":[\"" + bound() + "\"]}"));
        assertEquals("[{\"name\":\"sess\",\"domain\":\"secret-stub.test\",\"path\":\"/\",\"expiresAt\":null},"
                + "{\"name\":\"lang\",\"domain\":\"secret-stub.test\",\"path\":\"/\",\"expiresAt\":null}]",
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
                    "stopped: sends none, but the jar still takes its host's cookies");
        }
        try (var grant = running("bash skills/books/fetch.sh")) {
            setCookies = List.of();
            assertEquals("200 [] kept ok | sess=" + SESSION, get(grant, SecretProxyFixture.BOUND, "/profile"));
        }
    }

    @Test
    void aJarReadThatFailsSendsNothing() throws Exception {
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
    void aStoreThatFailsStillKeepsTheSetCookieFromTheCommandAndSaysWhy() throws Exception {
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
        assertEquals(List.of("sess", "pref"), stored().listed().stream().map(CookieJar.Listed::name).toList());
        assertEquals("sess=" + SESSION, stored().header(okhttp3.HttpUrl.get("https://" + bound() + "/"),
                utils.AppClock.now()));
    }

    @Test
    void aSkillDeclaringAJarStoresItAsOneWithoutBeingTold() {
        assertEquals("true", JsonParser.parseString(getContent(put("books", JAR, "{\"value\":" + quoted(exported())
                + ",\"hosts\":[\"" + bound() + "\"]}"))).getAsJsonObject().get("jar").toString());
        assertEquals("false", JsonParser.parseString(getContent(put("books", "PLAIN_KEY",
                "{\"value\":\"fake-plain-jf376\",\"hosts\":[\"" + bound() + "\"]}"))).getAsJsonObject().get("jar")
                .toString());
        assertEquals("[{\"name\":\"plain\",\"domain\":\"api.example.com\",\"path\":\"/\",\"expiresAt\":null}]",
                JsonParser.parseString(getContent(put("books", "TOLD_JAR", "{\"jar\":true,\"value\":"
                        + quoted("{\"plain\":\"fake-told-jf376\"}") + ",\"hosts\":[\"api.example.com\"]}")))
                        .getAsJsonObject().get("cookies").toString());
    }

    @Test
    void aJarIsRefusedWhatItCannotKeep() {
        assertEquals("A new cookie jar needs the cookies pasted.", refusal(put("books", JAR,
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
        assertEquals("sess=" + SESSION, stored().header(okhttp3.HttpUrl.get("https://" + bound() + "/"),
                utils.AppClock.now()), "a refused paste keeps the stored jar");
    }

    private static String refusal(play.mvc.Http.Response response) {
        assertStatus(400, response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString();
    }
}
