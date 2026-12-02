import com.google.gson.JsonParser;
import models.ChromeBridgeToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.FunctionalTest;
import utils.TokenHasher;


class ApiChromeBridgeControllerTest extends FunctionalTest {

    private static final String PASSWORD = "testpass-chrome-bridge";

    private static void clearTokens() {
        TxFixture.commitInFreshTx(() -> ChromeBridgeToken.deleteAll());
    }

    private static boolean tokenIsActive(String token) {
        return TxFixture.commitInFreshTx(() -> ChromeBridgeToken.findActiveByPlaintext(token) != null);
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
        assertFalse(TxFixture.commitInFreshTx(() -> ChromeBridgeToken.count() > 0));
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
}
