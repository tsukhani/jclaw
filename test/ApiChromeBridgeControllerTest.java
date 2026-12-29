import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.ChromeBridgeToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.FunctionalTest;
import services.ChromeBridge;
import services.Tx;
import utils.TokenHasher;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;


class ApiChromeBridgeControllerTest extends FunctionalTest {

    private static final String PASSWORD = "testpass-chrome-bridge";

    private static void clearTokens() {
        Tx.run(() -> ChromeBridgeToken.deleteAll());
    }

    private static boolean tokenIsActive(String token) {
        return Tx.run(() -> ChromeBridgeToken.findActiveByPlaintext(token) != null);
    }

    @BeforeEach
    void seed() {
        clearTokens();
        AuthFixture.seedAdminPassword(PASSWORD);
    }

    @AfterEach
    void cleanup() {
        clearTokens();
        AuthFixture.clearAdminPassword();
    }

    private void login() {
        var body = """
                {"username":"admin","password":"%s"}
                """.formatted(PASSWORD);
        assertIsOk(POST("/api/auth/login", "application/json", body));
    }

    @Test
    void anUnauthenticatedCallerIsRefusedAndNothingIsMinted() {
        assertStatus(401, POST("/api/chrome-bridge/pairing", "application/json", "{}"));
        assertStatus(401, GET("/api/chrome-bridge"));
        assertFalse(Tx.run(() -> ChromeBridgeToken.count() > 0));
    }

    @Test
    void pairingReturnsATokenThatVerifiesAndStatusThenReportsPaired() {
        login();
        assertEquals("{\"paired\":false}", getContent(GET("/api/chrome-bridge")));

        var response = POST("/api/chrome-bridge/pairing", "application/json", "{}");
        assertIsOk(response);
        var token = JsonParser.parseString(getContent(response)).getAsJsonObject().get("token").getAsString();

        assertTrue(token.startsWith(TokenHasher.TOKEN_PREFIX));
        assertTrue(tokenIsActive(token));
        assertEquals("{\"paired\":true}", getContent(GET("/api/chrome-bridge")));
    }

    @Test
    void statusNeverCarriesTheToken() {
        login();
        var token = JsonParser.parseString(getContent(POST("/api/chrome-bridge/pairing", "application/json", "{}")))
                .getAsJsonObject().get("token").getAsString();

        assertFalse(getContent(GET("/api/chrome-bridge")).contains(token));
    }

    @Test
    void unpairingRevokesTheCredential() {
        login();
        var token = JsonParser.parseString(getContent(POST("/api/chrome-bridge/pairing", "application/json", "{}")))
                .getAsJsonObject().get("token").getAsString();

        var response = DELETE("/api/chrome-bridge/pairing");
        assertIsOk(response);

        assertEquals("{\"paired\":false}", getContent(response));
        assertFalse(tokenIsActive(token));
    }

    @Test
    void unpairingDisconnectsTheBrowserAndFailsTheCallWaitingOnIt() throws Exception {
        login();
        assertIsOk(POST("/api/chrome-bridge/pairing", "application/json", "{}"));
        var browser = ChromeBridgeFixture.Fake.silent();
        ChromeBridgeFixture.with(browser, () -> {
            var answer = new CompletableFuture<String>();
            Thread.ofPlatform().start(() -> {
                try {
                    answer.complete(ChromeBridge.call("tabs_list", new JsonObject()).toString());
                } catch (ChromeBridge.BridgeException e) {
                    answer.complete(e.getMessage());
                }
            });
            AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("tabs_list"), browser.actions()));

            assertIsOk(DELETE("/api/chrome-bridge/pairing"));

            assertFalse(ChromeBridge.isConnected());
            assertTrue(browser.closed);
            assertEquals("The Chrome extension was unpaired.", answer.get(5, TimeUnit.SECONDS));
        });
    }
}
