import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.WebhookIngressGate;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.FunctionalTest;
import services.ConfigService;
import services.TailscaleFunnel;
import services.Tx;
import services.WireGuardAccess;
import utils.AppClock;
import utils.HttpFactories;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

/**
 * The WireGuard card's routes, the Funnel card's switch turning WireGuard off, the one-public-address rule on
 * {@code POST /api/config}, and the unauthenticated probe route a reachability check reaches (JF-800).
 */
class ApiWireGuardControllerTest extends FunctionalTest {

    private static final String URL = "https://jclaw.example.com";
    private static final String BIN = "/usr/bin/tailscale";
    private static final String RUNNING_STATUS = """
            {"BackendState":"Running","Self":{"DNSName":"jclaw-host.tailnet-abc.ts.net."}}""";
    private static final String WIREGUARD_WHILE_FUNNEL = "Tailscale Funnel is on. Turn it off before you turn "
            + "WireGuard on: JClaw uses one public address at a time.";
    private static final String FUNNEL_WHILE_WIREGUARD = "WireGuard is on. Turn it off before you turn Tailscale "
            + "Funnel on: JClaw uses one public address at a time.";

    private final List<List<String>> tailscaleCalls = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        putBack();
        AuthFixture.seedAdminPassword("changeme");
        TailscaleFunnel.setRunnerForTest((command, _) -> {
            tailscaleCalls.add(command);
            if (command.equals(List.of("which", "tailscale"))) return ok(BIN);
            if (command.equals(TailscaleFunnel.statusCmd(BIN))) return ok(RUNNING_STATUS);
            if (command.equals(TailscaleFunnel.funnelStatusCmd(BIN))) {
                return ok("https://jclaw-host.tailnet-abc.ts.net (Funnel on)\n|-- / proxy http://127.0.0.1:9000");
            }
            return ok("");
        });
    }

    @AfterEach
    void putBack() {
        Tx.run(() -> {
            ConfigService.delete(WireGuardAccess.CFG_ENABLED);
            ConfigService.delete(WireGuardAccess.CFG_PUBLIC_BASE_URL);
            ConfigService.delete(TailscaleFunnel.CFG_ENABLED);
        });
        TailscaleFunnel.resetForTest();
        WireGuardAccess.resetForTest();
        WireGuardAccess.syncMarker(WireGuardAccess.markerFile(), false);
        WebhookIngressGate.resetForTest();
        clearCookies();
    }

    // ----- GET and POST /api/wireguard -----

    @Test
    void theCardReadsOffWhenNothingIsSet() {
        login();
        var response = GET("/api/wireguard");

        assertIsOk(response);
        assertEquals("{\"enabled\":false,\"publicBaseUrl\":null,\"installed\":" + WireGuardAccess.installed()
                + ",\"state\":\"off\",\"reason\":null,\"checkedAt\":null,\"since\":null}", getContent(response));
    }

    @Test
    void theCardNeedsSignIn() {
        assertEquals(401, GET("/api/wireguard").status.intValue());
        assertEquals(401, POST("/api/wireguard", "application/json", "{\"enabled\":false}").status.intValue());
    }

    @Test
    void turningWireGuardOnStoresTheUrlAndShowsThatItAnswers() {
        login();
        WireGuardAccess.installTransportForTest(client(ApiWireGuardControllerTest::echoesTheNonce));

        var body = postWireGuard("{\"enabled\":true,\"publicBaseUrl\":\"" + URL + "/\"}");

        assertEquals(true, body.get("enabled").getAsBoolean());
        assertEquals(URL, body.get("publicBaseUrl").getAsString());
        assertEquals("answering", body.get("state").getAsString());
        assertTrue(body.get("reason").isJsonNull());
        assertEquals(body.get("checkedAt").getAsString(), body.get("since").getAsString());
        assertEquals("true", Tx.run(() -> ConfigService.get(WireGuardAccess.CFG_ENABLED)));
        assertTrue(Files.exists(WireGuardAccess.markerFile()));
        assertEquals(List.of(), tailscaleCalls, "Funnel was off, so tailscale is never asked");
    }

    @Test
    void theCardShowsWhyTheAddressDoesNotAnswer() {
        login();
        WireGuardAccess.installTransportForTest(client(_ -> {
            throw new IOException("Connection refused");
        }));

        var body = postWireGuard("{\"enabled\":true,\"publicBaseUrl\":\"" + URL + "\"}");

        assertEquals(true, body.get("enabled").getAsBoolean());
        assertEquals("not_answering", body.get("state").getAsString());
        assertEquals("The address did not answer: Connection refused", body.get("reason").getAsString());
    }

    @Test
    void theCardReportsWhenTheAddressStopsAnsweringAndWhenItAnswersAgain() {
        login();
        WireGuardAccess.installTransportForTest(client(ApiWireGuardControllerTest::echoesTheNonce));
        postWireGuard("{\"enabled\":true,\"publicBaseUrl\":\"" + URL + "\"}");

        WireGuardAccess.installTransportForTest(client(chain -> reply(chain, 502, "Bad Gateway")));
        WireGuardAccess.checkNow();
        var down = readCard();

        WireGuardAccess.installTransportForTest(client(ApiWireGuardControllerTest::echoesTheNonce));
        WireGuardAccess.checkNow();
        var back = readCard();

        assertEquals("not_answering", down.get("state").getAsString());
        assertEquals("The address answered HTTP 502. Check that the proxy forwards /api/webhooks/ to this JClaw.",
                down.get("reason").getAsString());
        assertEquals(down.get("checkedAt").getAsString(), down.get("since").getAsString());
        assertEquals("answering", back.get("state").getAsString());
        assertTrue(back.get("reason").isJsonNull());
    }

    @Test
    void turningWireGuardOnSwitchesFunnelOffAsFunnelsOwnSwitchDoes() {
        login();
        Tx.run(() -> ConfigService.set(TailscaleFunnel.CFG_ENABLED, "true"));
        WireGuardAccess.installTransportForTest(client(ApiWireGuardControllerTest::echoesTheNonce));

        var body = postWireGuard("{\"enabled\":true,\"publicBaseUrl\":\"" + URL + "\"}");

        assertEquals("answering", body.get("state").getAsString());
        assertEquals("false", Tx.run(() -> ConfigService.get(TailscaleFunnel.CFG_ENABLED)));
        assertEquals(List.of(TailscaleFunnel.resetCmd(BIN)), funnelCalls());
    }

    @Test
    void theFunnelCardReadsInstalledAndConnected() {
        login();

        var response = GET("/api/tailscale");

        assertIsOk(response);
        assertEquals("{\"enabled\":false,\"available\":true,\"installed\":true,"
                + "\"publicUrl\":\"https://jclaw-host.tailnet-abc.ts.net\",\"error\":null}", getContent(response));
    }

    @Test
    void theFunnelCardReadsNotInstalledWhenTheFoundProgramCannotStart() {
        login();
        TailscaleFunnel.setRunnerForTest((command, _) -> command.equals(List.of("which", "tailscale")) ? ok(BIN)
                : new TailscaleFunnel.ExecResult(TailscaleFunnel.ExecResult.NOT_STARTED, "",
                        "Cannot run program \"" + BIN + "\": error=2, No such file or directory", false));

        var response = GET("/api/tailscale");

        assertIsOk(response);
        assertEquals("{\"enabled\":false,\"available\":false,\"installed\":false,\"publicUrl\":null,"
                + "\"error\":\"Tailscale is not installed on this computer.\"}", getContent(response));
    }

    @Test
    void turningFunnelOnSwitchesWireGuardOff() {
        login();
        Tx.run(() -> {
            ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
            ConfigService.set(WireGuardAccess.CFG_ENABLED, "true");
        });
        WireGuardAccess.syncMarker(WireGuardAccess.markerFile(), true);

        var response = POST("/api/tailscale", "application/json", "{\"enabled\":true}");

        assertIsOk(response);
        assertEquals("false", Tx.run(() -> ConfigService.get(WireGuardAccess.CFG_ENABLED)));
        assertEquals("true", Tx.run(() -> ConfigService.get(TailscaleFunnel.CFG_ENABLED)));
        assertFalse(Files.exists(WireGuardAccess.markerFile()), "jclaw.sh may manage the funnel again");
        int port = Tx.run(TailscaleFunnel::configuredPort);
        assertEquals(List.of(TailscaleFunnel.enableCmd(BIN, port), TailscaleFunnel.funnelStatusCmd(BIN)),
                funnelCalls());
        assertEquals("off", readCard().get("state").getAsString());
        assertEquals(URL, readCard().get("publicBaseUrl").getAsString(), "the URL stays for the next switch-on");
    }

    @Test
    void turningFunnelOffResetsItAsBefore() {
        login();
        Tx.run(() -> ConfigService.set(TailscaleFunnel.CFG_ENABLED, "true"));

        assertIsOk(POST("/api/tailscale", "application/json", "{\"enabled\":false}"));

        assertEquals("false", Tx.run(() -> ConfigService.get(TailscaleFunnel.CFG_ENABLED)));
        assertEquals(List.of(TailscaleFunnel.resetCmd(BIN)), funnelCalls());
    }

    @Test
    void turningWireGuardOffKeepsItsUrlAndRemovesTheMarker() {
        login();
        WireGuardAccess.installTransportForTest(client(ApiWireGuardControllerTest::echoesTheNonce));
        postWireGuard("{\"enabled\":true,\"publicBaseUrl\":\"" + URL + "\"}");

        var body = postWireGuard("{\"enabled\":false}");

        assertEquals("{\"enabled\":false,\"publicBaseUrl\":\"" + URL + "\",\"installed\":" + WireGuardAccess.installed()
                + ",\"state\":\"off\",\"reason\":null,\"checkedAt\":null,\"since\":null}", body.toString());
        assertFalse(Files.exists(WireGuardAccess.markerFile()));
    }

    @Test
    void anInvalidUrlIsRefusedAndNothingIsStored() {
        login();

        var response = POST("/api/wireguard", "application/json",
                "{\"enabled\":true,\"publicBaseUrl\":\"http://jclaw.example.com/api\"}");

        assertEquals(400, response.status.intValue());
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("invalid_request", body.get("code").getAsString());
        assertEquals("The WireGuard public base URL (wireguard.publicBaseUrl) must be an https address with no "
                + "path, query or fragment, such as https://jclaw.example.com.", body.get("message").getAsString());
        assertNull(Tx.run(() -> ConfigService.get(WireGuardAccess.CFG_PUBLIC_BASE_URL)));
        assertNull(Tx.run(() -> ConfigService.get(WireGuardAccess.CFG_ENABLED)));
    }

    @Test
    void wireGuardWithNoUrlStaysOffAndFunnelIsLeftAlone() {
        login();
        Tx.run(() -> ConfigService.set(TailscaleFunnel.CFG_ENABLED, "true"));

        var response = POST("/api/wireguard", "application/json", "{\"enabled\":true}");

        assertEquals(400, response.status.intValue());
        assertEquals("Enter the public base URL of the proxy on your WireGuard peer before you turn WireGuard on.",
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString());
        assertEquals("true", Tx.run(() -> ConfigService.get(TailscaleFunnel.CFG_ENABLED)));
        assertEquals(List.of(), tailscaleCalls);
    }

    @Test
    void aBodyWithoutTheSwitchIsRefused() {
        login();

        assertEquals(400, POST("/api/wireguard", "application/json", "{}").status.intValue());
        assertEquals(400, POST("/api/wireguard", "application/json",
                "{\"publicBaseUrl\":\"" + URL + "\"}").status.intValue());
        assertNull(Tx.run(() -> ConfigService.get(WireGuardAccess.CFG_PUBLIC_BASE_URL)));
    }

    // ----- POST and DELETE /api/config -----

    @Test
    void theConfigApiRefusesFunnelWhileWireGuardIsOn() {
        login();
        Tx.run(() -> {
            ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
            ConfigService.set(WireGuardAccess.CFG_ENABLED, "true");
        });

        var response = POST("/api/config", "application/json",
                "{\"key\":\"tailscale.funnel.enabled\",\"value\":\"true\"}");

        assertEquals(403, response.status.intValue());
        assertEquals(FUNNEL_WHILE_WIREGUARD,
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString());
        assertNull(Tx.run(() -> ConfigService.get(TailscaleFunnel.CFG_ENABLED)));
    }

    @Test
    void theConfigApiRefusesWireGuardWhileFunnelIsOn() {
        login();
        Tx.run(() -> {
            ConfigService.set(TailscaleFunnel.CFG_ENABLED, "true");
            ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
        });

        var response = POST("/api/config", "application/json",
                "{\"key\":\"wireguard.enabled\",\"value\":\"true\"}");

        assertEquals(403, response.status.intValue());
        assertEquals(WIREGUARD_WHILE_FUNNEL,
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString());
        assertNull(Tx.run(() -> ConfigService.get(WireGuardAccess.CFG_ENABLED)));
    }

    @Test
    void deletingOneSwitchThroughTheConfigApiLetsTheOtherOn() {
        login();
        Tx.run(() -> ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL));
        assertIsOk(POST("/api/config", "application/json", "{\"key\":\"wireguard.enabled\",\"value\":\"true\"}"));
        assertTrue(Files.exists(WireGuardAccess.markerFile()));

        assertIsOk(DELETE("/api/config/wireguard.enabled"));
        assertFalse(Files.exists(WireGuardAccess.markerFile()));
        assertIsOk(POST("/api/config", "application/json",
                "{\"key\":\"tailscale.funnel.enabled\",\"value\":\"true\"}"));

        assertIsOk(DELETE("/api/config/tailscale.funnel.enabled"));
        assertIsOk(POST("/api/config", "application/json", "{\"key\":\"wireguard.enabled\",\"value\":\"true\"}"));
        assertEquals("true", Tx.run(() -> ConfigService.get(WireGuardAccess.CFG_ENABLED)));
    }

    // ----- GET /api/webhooks/reachability -----

    @Test
    void aPendingNonceIsAnsweredOnceWithoutSignIn() {
        var nonce = WireGuardAccess.mintNonce();

        var first = GET("/api/webhooks/reachability?nonce=" + nonce);
        var second = GET("/api/webhooks/reachability?nonce=" + nonce);

        assertIsOk(first);
        assertEquals(nonce, getContent(first));
        assertEquals(404, second.status.intValue());
        assertEquals("Not Found", getContent(second));
    }

    @Test
    void anythingButAPendingNonceIsNotFound() {
        var expired = AppClock.callWith(Clock.fixed(AppClock.now().minus(Duration.ofSeconds(31)), ZoneOffset.UTC),
                WireGuardAccess::mintNonce);

        for (var path : List.of("/api/webhooks/reachability", "/api/webhooks/reachability?nonce=",
                "/api/webhooks/reachability?nonce=never-minted",
                "/api/webhooks/reachability?nonce=" + "a".repeat(65),
                "/api/webhooks/reachability?nonce=" + expired)) {
            var response = GET(path);
            assertEquals(404, response.status.intValue(), path);
            assertEquals("Not Found", getContent(response), path);
        }
    }

    @Test
    void theProbeAnswersSixtyRequestsAMinuteFromOneAddress() {
        IntStream.range(0, 60).forEach(i -> assertEquals(404,
                GET("/api/webhooks/reachability?nonce=x").status.intValue(), "request " + (i + 1)));
        var nonce = WireGuardAccess.mintNonce();

        var sixtyFirst = GET("/api/webhooks/reachability?nonce=" + nonce);

        assertEquals(429, sixtyFirst.status.intValue());
        assertEquals("rate_limited",
                JsonParser.parseString(getContent(sixtyFirst)).getAsJsonObject().get("code").getAsString());
    }

    @Test
    void aCheckThroughAProxyForwardingOnlyTheWebhookPathsReachesThisJvm() {
        Tx.run(() -> {
            ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
            ConfigService.set(WireGuardAccess.CFG_ENABLED, "true");
        });
        var forwarded = new CopyOnWriteArrayList<String>();
        Interceptor proxy = chain -> {
            var url = chain.request().url();
            if (!url.encodedPath().startsWith("/api/webhooks/")) return reply(chain, 404, "Not Found");
            forwarded.add(url.encodedPath());
            var answer = GET(url.encodedPath() + "?" + url.encodedQuery());
            return reply(chain, answer.status, getContent(answer));
        };

        var check = HttpFactories.callWith(client(proxy), WireGuardAccess::checkNow);

        assertNotNull(check);
        assertEquals(WireGuardAccess.State.ANSWERING, check.state());
        assertNull(check.reason());
        assertEquals(List.of("/api/webhooks/reachability"), forwarded);
        assertEquals(404, HttpFactories.callWith(client(proxy), () -> status(URL + "/api/status")));
    }

    @Test
    void aCheckThatReachesAnotherJClawDoesNotAnswer() {
        Tx.run(() -> {
            ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
            ConfigService.set(WireGuardAccess.CFG_ENABLED, "true");
        });
        Interceptor otherInstance = chain -> {
            var url = chain.request().url();
            var answer = GET(url.encodedPath() + "?nonce=minted-by-another-jvm");
            return reply(chain, answer.status, getContent(answer));
        };

        var check = HttpFactories.callWith(client(otherInstance), WireGuardAccess::checkNow);

        assertNotNull(check);
        assertEquals("The address answered HTTP 404. Check that the proxy forwards /api/webhooks/ to this JClaw.",
                check.reason());
    }

    // ----- helpers -----

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    private static JsonObject postWireGuard(String json) {
        var response = POST("/api/wireguard", "application/json", json);
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static JsonObject readCard() {
        var response = GET("/api/wireguard");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private List<List<String>> funnelCalls() {
        return tailscaleCalls.stream().filter(c -> c.contains("funnel")).toList();
    }

    private static TailscaleFunnel.ExecResult ok(String stdout) {
        return new TailscaleFunnel.ExecResult(0, stdout, "", false);
    }

    private static Response echoesTheNonce(Interceptor.Chain chain) {
        return reply(chain, 200, chain.request().url().queryParameter("nonce"));
    }

    private static int status(String url) {
        try (var response = HttpFactories.generalGuarded().newCall(new Request.Builder().url(url).build()).execute()) {
            return response.code();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static OkHttpClient client(Interceptor stub) {
        return new OkHttpClient.Builder().addInterceptor(stub).build();
    }

    private static Response reply(Interceptor.Chain chain, int code, String body) {
        return new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("stub")
                .body(ResponseBody.create(body, null))
                .build();
    }
}
