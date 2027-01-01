import channels.WhatsAppCloudApiProbe;
import channels.WhatsAppCobaltRunner;
import channels.WhatsAppCobaltSession;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import it.auties.whatsapp.api.QrHandler;
import it.auties.whatsapp.api.Whatsapp;
import models.Agent;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AtomicDirSwap;
import services.Tx;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;


/**
 * Functional HTTP tests for {@code ApiWhatsAppBindingsController} (JCLAW-444 +
 * JCLAW-445), behind {@code /api/channels/whatsapp/bindings}.
 *
 * <p>The Graph probe is stubbed via {@link WhatsAppCloudApiProbe#installForTest}
 * so the suite never touches the network; the default stub verifies, and the
 * failure tests install a {@code Failed} stub.
 */
class ApiWhatsAppBindingsControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        // Default: every Cloud-API probe verifies. Failure tests override this.
        WhatsAppCloudApiProbe.installForTest((_, _) ->
                new WhatsAppCloudApiProbe.Verified("Test Biz", "+1 555-0000"));
    }

    @AfterEach
    void teardown() {
        WhatsAppCloudApiProbe.clearForTest();
        // The WhatsApp-Web bindings these tests create register sessions a later class in this JVM would find.
        WhatsAppCobaltRunner.stop();
    }

    private void login() {
        var response = POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}");
        assertIsOk(response);
    }

    private Long seedAgent(String name) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            return agent.id;
        });
    }

    private Long seedDisabledAgent(String name) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = false;
            agent.save();
            return agent.id;
        });
    }

    private Long seedCloudBinding(Long agentId, String phoneNumberId) {
        return Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            var b = new WhatsAppBinding();
            b.agent = agent;
            b.transport = WhatsAppTransport.CLOUD_API;
            b.phoneNumberId = phoneNumberId;
            b.accessToken = "seed-access-token";
            b.enabled = true;
            b.save();
            return b.id;
        });
    }

    private static Long mainAgentId() {
        return Tx.run(() -> ConversationTagToolTest.mainAgent().id);
    }

    /** A 400 whose code and message are the Main Agent's Cloud API refusal. */
    private static void assertRefusedForMain(Http.Response response) {
        assertEquals(400, response.status.intValue());
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("invalid_request", "The Main Agent can use WhatsApp only through WhatsApp Web: a Cloud API "
                        + "binding has no owner number, so it would answer anyone who messages it."),
                List.of(body.get("code").getAsString(), body.get("message").getAsString()));
    }

    // ===== JF-1070: the Main Agent binds WhatsApp only through WhatsApp Web =====

    @Test
    void theMainAgentCannotTakeACloudApiBinding() {
        login();
        var mainId = mainAgentId();
        var response = POST("/api/channels/whatsapp/bindings", "application/json", """
                {"transport": "CLOUD_API", "phoneNumberId": "phone-main", "accessToken": "tok",
                 "agentId": %d}
                """.formatted(mainId));

        assertRefusedForMain(response);
        // A lambda: WhatsAppBinding::count binds to GenericModel.count(), which throws (S1612).
        assertEquals(0L, (long) Tx.run(() -> WhatsAppBinding.count()), "nothing is saved");
    }

    @Test
    void theMainAgentTakesAWhatsAppWebBinding() {
        login();
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"WHATSAPP_WEB\", \"agentId\": %d}".formatted(mainAgentId()));
        assertIsOk(response);
        assertEquals("WHATSAPP_WEB", JsonParser.parseString(getContent(response)).getAsJsonObject()
                .get("transport").getAsString());
    }

    @Test
    void switchingTheMainAgentsBindingToTheCloudApiIsRefusedAndChangesNothing() {
        login();
        var id = seedDisabledWebBinding(mainAgentId());
        var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"transport\": \"CLOUD_API\", \"phoneNumberId\": \"phone-main\", \"accessToken\": \"tok\"}");

        assertRefusedForMain(response);
        assertEquals(List.of("WHATSAPP_WEB", "null"), Tx.run(() -> {
            WhatsAppBinding b = WhatsAppBinding.findById(id);
            return List.of(b.transport.name(), Objects.toString(b.phoneNumberId));
        }));
    }

    @Test
    void aCustomAgentsCloudBindingCannotBeRepointedAtTheMainAgent() {
        login();
        var shop = seedAgent("wb-repoint-shop");
        var id = seedCloudBinding(shop, "phone-shop");
        var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"agentId\": %d}".formatted(mainAgentId()));

        assertRefusedForMain(response);
        assertEquals(shop, Tx.run(() -> ((WhatsAppBinding) WhatsAppBinding.findById(id)).agent.id));
    }

    // ===== Auth gate =====

    @Test
    void listRequiresAuth() {
        assertEquals(401, GET("/api/channels/whatsapp/bindings").status.intValue());
    }

    @Test
    void createRequiresAuth() {
        assertEquals(401, POST("/api/channels/whatsapp/bindings",
                "application/json", "{}").status.intValue());
    }

    @Test
    void pairRequiresAuth() {
        assertEquals(401, POST("/api/channels/whatsapp/bindings/1/pair",
                "application/json", "{}").status.intValue());
    }

    @Test
    void updateRequiresAuth() {
        assertEquals(401, PUT("/api/channels/whatsapp/bindings/1",
                "application/json", "{}").status.intValue());
    }

    @Test
    void deleteRequiresAuth() {
        assertEquals(401, DELETE("/api/channels/whatsapp/bindings/1").status.intValue());
    }

    // ===== List =====

    @Test
    void listReturnsEmptyArrayWhenNoBindings() {
        login();
        var response = GET("/api/channels/whatsapp/bindings");
        assertIsOk(response);
        assertEquals("[]", getContent(response).trim());
    }

    @Test
    void listReturnsTheLastDeliveryFailure() {
        login();
        var id = seedCloudBinding(seedAgent("wb-delivery-failure"), "phone-delivery-failure");
        var plain = seedCloudBinding(seedAgent("wb-delivery-none"), "phone-delivery-none");
        Tx.run(() -> {
            WhatsAppBinding.recordDeliveryFailure(id, Instant.ofEpochSecond(1751142888L),
                    131042, "There was an error related to your payment method");
            return null;
        });

        var arr = JsonParser.parseString(getContent(GET("/api/channels/whatsapp/bindings"))).getAsJsonArray();
        JsonObject failed = null;
        JsonObject clean = null;
        for (var el : arr) {
            var o = el.getAsJsonObject();
            if (o.get("id").getAsLong() == id) failed = o;
            if (o.get("id").getAsLong() == plain) clean = o;
        }
        assertNotNull(failed);
        assertEquals("2025-06-28T20:34:48Z", failed.get("lastDeliveryFailureAt").getAsString());
        assertEquals(131042, failed.get("lastDeliveryFailureCode").getAsInt());
        assertEquals("There was an error related to your payment method",
                failed.get("lastDeliveryFailureTitle").getAsString());
        assertNotNull(clean);
        assertTrue(clean.get("lastDeliveryFailureAt") == null || clean.get("lastDeliveryFailureAt").isJsonNull());
    }

    // ===== Create =====

    @Test
    void createCloudApiBindingSucceedsAndElidesSecrets() {
        login();
        var agentId = seedAgent("wb-create-cloud");
        var body = """
                {"transport": "CLOUD_API", "phoneNumberId": "phone-123",
                 "accessToken": "tok-secret", "appSecret": "app-secret",
                 "verifyToken": "verify-secret", "agentId": %d}
                """.formatted(agentId);
        var response = POST("/api/channels/whatsapp/bindings", "application/json", body);
        assertIsOk(response);
        var content = getContent(response);
        var obj = JsonParser.parseString(content).getAsJsonObject();
        assertEquals("CLOUD_API", obj.get("transport").getAsString());
        assertEquals("phone-123", obj.get("phoneNumberId").getAsString());
        assertTrue(obj.get("hasAccessToken").getAsBoolean());
        assertTrue(obj.get("hasAppSecret").getAsBoolean());
        assertTrue(obj.get("hasVerifyToken").getAsBoolean());
        assertTrue(obj.get("enabled").getAsBoolean());
        // Secrets must never be serialized into the projection.
        assertFalse(content.contains("tok-secret"), "accessToken must be elided");
        assertFalse(content.contains("app-secret"), "appSecret must be elided");
        assertFalse(content.contains("verify-secret"), "verifyToken must be elided");
    }

    @Test
    void createCloudApiBindingRoundTripsDefaultTarget() {
        // JCLAW-425: the proactive-send recipient is an identifier (like phoneNumberId),
        // not a secret, so it must round-trip in the projection for the form to display
        // and edit it.
        login();
        var agentId = seedAgent("wb-create-default-target");
        var body = """
                {"transport": "CLOUD_API", "phoneNumberId": "phone-dt",
                 "accessToken": "tok", "defaultTarget": "+15551234567", "agentId": %d}
                """.formatted(agentId);
        var response = POST("/api/channels/whatsapp/bindings", "application/json", body);
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("+15551234567", obj.get("defaultTarget").getAsString(),
                "the default recipient must round-trip in the projection");
    }

    @Test
    void updateSetsAndClearsDefaultTarget() {
        // JCLAW-425: defaultTarget is plain config (not a secret) — a present key
        // replaces, including clearing to null. (Secrets are blank-to-keep instead.)
        login();
        var agentId = seedAgent("wb-update-default-target");
        var id = seedCloudBinding(agentId, "phone-dt-upd");
        // Set it. The update sends only defaultTarget, so no credential re-probe runs.
        var setResp = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"defaultTarget\": \"+15559876543\"}");
        assertIsOk(setResp);
        var setObj = JsonParser.parseString(getContent(setResp)).getAsJsonObject();
        assertEquals("+15559876543", setObj.get("defaultTarget").getAsString());
        // Clear it: a present-but-blank value resets the stored recipient to null.
        var clrResp = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"defaultTarget\": \"\"}");
        assertIsOk(clrResp);
        var clrObj = JsonParser.parseString(getContent(clrResp)).getAsJsonObject();
        assertTrue(clrObj.get("defaultTarget").isJsonNull(),
                "a present-but-blank defaultTarget must clear the stored value");
    }

    @Test
    void createWhatsappWebBindingNeedsOnlyAgent() {
        login();
        var agentId = seedAgent("wb-create-web");
        var body = """
                {"transport": "WHATSAPP_WEB", "agentId": %d}
                """.formatted(agentId);
        var response = POST("/api/channels/whatsapp/bindings", "application/json", body);
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("WHATSAPP_WEB", obj.get("transport").getAsString());
        assertTrue(obj.get("phoneNumberId").isJsonNull(), "WhatsApp-Web has no phone number id");
        assertFalse(obj.get("hasAccessToken").getAsBoolean());
    }

    // ===== JF-1265: a binding's Cobalt session folder =====

    private Long createdWebBinding(String agentName) {
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"WHATSAPP_WEB\", \"agentId\": %d}".formatted(seedAgent(agentName)));
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject().get("id").getAsLong();
    }

    private static Path sessionHoldingKeys(Long bindingId) throws IOException {
        var folder = new WhatsAppCobaltSession(bindingId).sessionDir();
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("keys.proto"), "keys");
        return folder;
    }

    @Test
    void deletingAWhatsAppWebBindingRemovesItsSessionFolder() throws IOException {
        login();
        var id = createdWebBinding("wb-delete-folder");
        var folder = sessionHoldingKeys(id);
        try {
            assertIsOk(DELETE("/api/channels/whatsapp/bindings/" + id));

            assertFalse(Files.exists(folder));
        } finally {
            AtomicDirSwap.deleteRecursive(folder);
        }
    }

    /** A Cobalt instance built as the session builds it, never connected, for {@code bindingId}. */
    private static Whatsapp cobaltFor(Long bindingId) {
        return Whatsapp.webBuilder().serializer(WhatsAppCobaltSession.serializer(bindingId))
                .newConnection(new WhatsAppCobaltSession(bindingId).sessionUuid())
                .unregistered(QrHandler.toPlainString(_ -> { }));
    }

    /** Cobalt's own writes: when WhatsApp answers a close, and from the shutdown hook it adds per connection. */
    private static void cobaltWritesItsSession(Whatsapp wa) {
        wa.keys().serialize(false);
        wa.store().serialize(false);
    }

    @Test
    void aDeletedWhatsAppWebBindingsCobaltSessionWritesNothingMore() throws IOException {
        login();
        var id = createdWebBinding("wb-delete-no-writes");
        var wa = cobaltFor(id);
        var folder = new WhatsAppCobaltSession(id).sessionDir();
        try {
            assertIsOk(DELETE("/api/channels/whatsapp/bindings/" + id));

            cobaltWritesItsSession(wa);

            assertFalse(Files.exists(folder), "Cobalt wrote the deleted binding's session again");
        } finally {
            AtomicDirSwap.deleteRecursive(folder);
        }
    }

    @Test
    void aWhatsAppWebBindingsCobaltSessionIsWrittenWhileTheBindingExists() throws IOException {
        login();
        var id = createdWebBinding("wb-live-writes");
        var wa = cobaltFor(id);
        var folder = new WhatsAppCobaltSession(id).sessionDir();
        try {
            cobaltWritesItsSession(wa);

            var store = folder.resolve("web").resolve(new WhatsAppCobaltSession(id).sessionUuid().toString())
                    .resolve("store.proto");
            assertTrue(Files.isRegularFile(store), "no store.proto at " + store);
        } finally {
            AtomicDirSwap.deleteRecursive(folder);
        }
    }

    @Test
    void disablingAWhatsAppWebBindingKeepsItsSessionFolder() throws IOException {
        login();
        var id = createdWebBinding("wb-disable-folder");
        var folder = sessionHoldingKeys(id);
        try {
            assertIsOk(PUT("/api/channels/whatsapp/bindings/" + id, "application/json", "{\"enabled\": false}"));

            assertFalse(WhatsAppCobaltRunner.activeBindingIds().contains(id));
            try (var files = Files.list(folder)) {
                assertEquals(List.of("keys.proto"), files.map(p -> p.getFileName().toString()).toList());
            }
        } finally {
            AtomicDirSwap.deleteRecursive(folder);
        }
    }

    // ===== JF-1265: Pair again =====

    private Long seedWebBinding(String agentName, boolean enabled, String pairedJid) {
        var agentId = seedAgent(agentName);
        return Tx.run(() -> {
            var b = new WhatsAppBinding();
            b.agent = Agent.findById(agentId);
            b.transport = WhatsAppTransport.WHATSAPP_WEB;
            b.enabled = enabled;
            b.pairedJid = pairedJid;
            b.save();
            return b.id;
        });
    }

    private String pair(Long id) {
        var response = POST("/api/channels/whatsapp/bindings/" + id + "/pair", "application/json", "{}");
        assertIsOk(response);
        return getContent(response);
    }

    @Test
    void pairingAnUnpairedWebBindingWithNoSessionStartsOne() {
        login();
        var id = seedWebBinding("wb-pair-start", true, null);
        assertFalse(WhatsAppCobaltRunner.activeBindingIds().contains(id));

        assertEquals("{\"started\":true}", pair(id));
        assertTrue(WhatsAppCobaltRunner.activeBindingIds().contains(id));
    }

    @Test
    void pairingAWebBindingThatHasASessionStartsNothing() {
        login();
        var id = createdWebBinding("wb-pair-live");
        assertTrue(WhatsAppCobaltRunner.activeBindingIds().contains(id));

        assertEquals("{\"started\":false}", pair(id));
    }

    @Test
    void pairingADisabledPairedOrCloudApiBindingStartsNothing() {
        login();
        var disabled = seedWebBinding("wb-pair-disabled", false, null);
        var paired = seedWebBinding("wb-pair-paired", true, "15551230000@s.whatsapp.net");
        var cloud = seedCloudBinding(seedAgent("wb-pair-cloud"), "phone-pair-cloud");

        assertEquals(List.of("{\"started\":false}", "{\"started\":false}", "{\"started\":false}"),
                List.of(pair(disabled), pair(paired), pair(cloud)));
        assertFalse(WhatsAppCobaltRunner.activeBindingIds().contains(disabled));
        assertFalse(WhatsAppCobaltRunner.activeBindingIds().contains(paired));
    }

    @Test
    void pairingAnUnknownBindingIsNotFound() {
        login();
        assertEquals(404, POST("/api/channels/whatsapp/bindings/999999999/pair", "application/json", "{}")
                .status.intValue());
    }

    // ===== JCLAW-1408: WhatsApp-Web owner number =====

    private Long seedDisabledWebBinding(Long agentId) {
        return Tx.run(() -> {
            var b = new WhatsAppBinding();
            b.agent = Agent.findById(agentId);
            b.transport = WhatsAppTransport.WHATSAPP_WEB;
            b.enabled = false;
            b.save();
            return b.id;
        });
    }

    private static String storedOwnerNumber(Long id) {
        return Tx.run(() -> ((WhatsAppBinding) WhatsAppBinding.findById(id)).ownerNumber);
    }

    @Test
    void createStoresTheOwnerNumberAtBothDigitBounds() {
        login();
        for (var number : new String[] {"+1234567", "+123456789012345"}) {
            var agentId = seedAgent("wb-owner-create-" + number.length());
            var response = POST("/api/channels/whatsapp/bindings", "application/json", """
                    {"transport": "WHATSAPP_WEB", "agentId": %d, "enabled": false, "ownerNumber": "%s"}
                    """.formatted(agentId, number));
            assertIsOk(response);
            var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
            assertEquals(number, obj.get("ownerNumber").getAsString());
        }
    }

    @Test
    void createRejectsAMalformedOwnerNumber() {
        login();
        var agentId = seedAgent("wb-owner-create-bad");
        var response = POST("/api/channels/whatsapp/bindings", "application/json", """
                {"transport": "WHATSAPP_WEB", "agentId": %d, "enabled": false, "ownerNumber": "+123456"}
                """.formatted(agentId));
        assertEquals(400, response.status.intValue());
        assertTrue(getContent(response).contains("E.164"), getContent(response));
        assertEquals(0L, (long) Tx.run(() -> WhatsAppBinding.count("agent.id = ?1", agentId)));
    }

    @Test
    void updateNormalizesTheOwnerNumberAtBothDigitBounds() {
        login();
        var id = seedDisabledWebBinding(seedAgent("wb-owner-update"));
        var seven = PUT("/api/channels/whatsapp/bindings/" + id, "application/json", "{\"ownerNumber\": \"1234567\"}");
        assertIsOk(seven);
        assertEquals("+1234567", JsonParser.parseString(getContent(seven)).getAsJsonObject()
                .get("ownerNumber").getAsString());
        var fifteen = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"ownerNumber\": \"+1 (234) 567-890-12345\"}");
        assertIsOk(fifteen);
        assertEquals("+123456789012345", JsonParser.parseString(getContent(fifteen)).getAsJsonObject()
                .get("ownerNumber").getAsString());
    }

    @Test
    void updateRejectsAMalformedOwnerNumberAndKeepsTheStoredOne() {
        login();
        var id = seedDisabledWebBinding(seedAgent("wb-owner-update-bad"));
        assertIsOk(PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"ownerNumber\": \"+15551234567\"}"));
        for (var bad : new String[] {"+123456", "+1234567890123456", "+1555abc4567", "0412 345 678"}) {
            var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                    "{\"ownerNumber\": \"" + bad + "\", \"enabled\": true}");
            assertEquals(400, response.status.intValue(), bad);
            assertEquals("+15551234567", storedOwnerNumber(id), bad);
        }
    }

    @Test
    void updateClearsTheOwnerNumber() {
        login();
        var id = seedDisabledWebBinding(seedAgent("wb-owner-clear"));
        for (var clear : new String[] {"\"\"", "null"}) {
            assertIsOk(PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                    "{\"ownerNumber\": \"+15551234567\"}"));
            var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                    "{\"ownerNumber\": " + clear + "}");
            assertIsOk(response);
            assertTrue(JsonParser.parseString(getContent(response)).getAsJsonObject()
                    .get("ownerNumber").isJsonNull(), clear);
            assertNull(storedOwnerNumber(id), clear);
        }
    }

    @Test
    void createRequiresAgentId() {
        login();
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"CLOUD_API\", \"phoneNumberId\": \"p\", \"accessToken\": \"t\"}");
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createCloudApiRequiresPhoneNumberId() {
        login();
        var agentId = seedAgent("wb-no-phone");
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"CLOUD_API\", \"accessToken\": \"t\", \"agentId\": %d}".formatted(agentId));
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createCloudApiRequiresAccessToken() {
        login();
        var agentId = seedAgent("wb-no-token");
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"CLOUD_API\", \"phoneNumberId\": \"p\", \"agentId\": %d}".formatted(agentId));
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createRejectsDisabledAgent() {
        login();
        var agentId = seedDisabledAgent("wb-disabled");
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"CLOUD_API\", \"phoneNumberId\": \"p\", \"accessToken\": \"t\", \"agentId\": %d}"
                        .formatted(agentId));
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createRejectsDuplicatePhoneNumberId() {
        login();
        var agentA = seedAgent("wb-dup-a");
        seedCloudBinding(agentA, "phone-dup");
        var agentB = seedAgent("wb-dup-b");
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"CLOUD_API\", \"phoneNumberId\": \"phone-dup\", \"accessToken\": \"t\", \"agentId\": %d}"
                        .formatted(agentB));
        assertEquals(409, response.status.intValue());
    }

    @Test
    void createRejectsAgentAlreadyBound() {
        login();
        var agentId = seedAgent("wb-already-bound");
        seedCloudBinding(agentId, "phone-first");
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"CLOUD_API\", \"phoneNumberId\": \"phone-second\", \"accessToken\": \"t\", \"agentId\": %d}"
                        .formatted(agentId));
        assertAgentAlreadyBound(response);
    }

    /** The 409 an agent already backing a binding on this channel gets, with that code's own template row. */
    private static void assertAgentAlreadyBound(Http.Response response) {
        assertEquals(409, response.status.intValue());
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("agent_already_bound", "That agent already backs another binding on this channel."),
                List.of(body.get("code").getAsString(), body.getAsJsonObject("template").get("whatBroke").getAsString()));
    }

    // ===== Update =====

    @Test
    void updateTogglesEnabled() {
        login();
        var agentId = seedAgent("wb-toggle");
        var bindingId = seedCloudBinding(agentId, "phone-toggle");
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"enabled\": false}");
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertFalse(obj.get("enabled").getAsBoolean());
    }

    @Test
    void newMessagesInterruptOnlyOnceTurnedOnAndAnotherEditLeavesTheSettingAlone() {
        login();
        var bindingId = seedCloudBinding(seedAgent("wb-interrupt"), "phone-interrupt");
        assertFalse(newMessageInterruptsListed(), "off until turned on");

        assertTrue(newMessageInterruptsAfter(bindingId, "{\"newMessageInterrupts\": true}"));
        assertTrue(newMessageInterruptsAfter(bindingId, "{\"templateName\": \"late_reply\"}"), "not in the body, so kept");
        assertTrue(newMessageInterruptsListed());
        assertFalse(newMessageInterruptsAfter(bindingId, "{\"newMessageInterrupts\": false}"));
        assertFalse(newMessageInterruptsListed());
    }

    @Test
    void aNewMessageInterruptsValueThatIsNotABooleanIsRefusedAndChangesNothing() {
        login();
        var bindingId = seedCloudBinding(seedAgent("wb-interrupt-bad"), "phone-interrupt-bad");

        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId, "application/json",
                "{\"newMessageInterrupts\": \"yes\"}");

        assertEquals(400, response.status.intValue());
        assertFalse(newMessageInterruptsListed());
    }

    @Test
    void aNewBindingStoresWhetherNewMessagesInterrupt() {
        login();
        assertIsOk(POST("/api/channels/whatsapp/bindings", "application/json", """
                {"transport": "CLOUD_API", "agentId": %d, "phoneNumberId": "phone-interrupt-new", "accessToken": "t",
                 "newMessageInterrupts": true}
                """.formatted(seedAgent("wb-interrupt-new"))));

        assertTrue(newMessageInterruptsListed());
    }

    private static boolean newMessageInterruptsAfter(Long bindingId, String body) {
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId, "application/json", body);
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject().get("newMessageInterrupts").getAsBoolean();
    }

    private static boolean newMessageInterruptsListed() {
        return JsonParser.parseString(getContent(GET("/api/channels/whatsapp/bindings"))).getAsJsonArray()
                .get(0).getAsJsonObject().get("newMessageInterrupts").getAsBoolean();
    }

    @Test
    void updateKeepsAccessTokenWhenNotProvided() {
        login();
        var agentId = seedAgent("wb-keep-secret");
        var bindingId = seedCloudBinding(agentId, "phone-keep");
        // An update that doesn't send accessToken must leave the stored one intact.
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"enabled\": true}");
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertTrue(obj.get("hasAccessToken").getAsBoolean(), "blank update must keep the existing token");
    }

    @Test
    void updateRejectsDuplicatePhoneNumberId() {
        login();
        var agentA = seedAgent("wb-upd-dup-a");
        seedCloudBinding(agentA, "phone-A");
        var agentB = seedAgent("wb-upd-dup-b");
        var bindingB = seedCloudBinding(agentB, "phone-B");
        // Re-pointing binding B at binding A's number must 409.
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingB,
                "application/json", "{\"phoneNumberId\": \"phone-A\"}");
        assertEquals(409, response.status.intValue());
    }

    @Test
    void updateSwitchesTransport() {
        login();
        var agentId = seedAgent("wb-switch");
        var bindingId = seedCloudBinding(agentId, "phone-switch");
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"transport\": \"WHATSAPP_WEB\"}");
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("WHATSAPP_WEB", obj.get("transport").getAsString());
    }

    // ===== JCLAW-445: credential verification =====

    @Test
    void createCachesVerifiedNameAndDisplayNumberOnSuccess() {
        login();
        var agentId = seedAgent("wb-verify-ok");
        WhatsAppCloudApiProbe.installForTest((_, _) ->
                new WhatsAppCloudApiProbe.Verified("Acme Corp", "+1 555-0100"));
        var body = """
                {"transport": "CLOUD_API", "phoneNumberId": "phone-verify",
                 "accessToken": "tok", "agentId": %d}
                """.formatted(agentId);
        var response = POST("/api/channels/whatsapp/bindings", "application/json", body);
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("Acme Corp", obj.get("verifiedName").getAsString(),
                "the probe's verified name must be cached + surfaced");
        assertEquals("+1 555-0100", obj.get("displayPhoneNumber").getAsString());
    }

    @Test
    void createRejectsFailedProbeWith422AndDoesNotPersist() {
        login();
        var agentId = seedAgent("wb-verify-fail");
        WhatsAppCloudApiProbe.installForTest((_, _) ->
                new WhatsAppCloudApiProbe.Failed("Invalid OAuth access token"));
        var body = """
                {"transport": "CLOUD_API", "phoneNumberId": "phone-bad",
                 "accessToken": "tok-bad", "agentId": %d}
                """.formatted(agentId);
        var response = POST("/api/channels/whatsapp/bindings", "application/json", body);
        assertEquals(422, response.status.intValue());
        assertTrue(getContent(response).contains("Invalid OAuth access token"),
                "422 body should surface the probe reason");
        // Nothing persisted. (S1612: kept as a lambda — Play enhances each entity
        // with its own static count(); a method reference binds to the base
        // GenericModel.count() and fails with "annotate with @Entity" at runtime.)
        long count = Tx.run(() -> WhatsAppBinding.count());
        assertEquals(0, count, "a failed probe must not persist the binding");
    }

    @Test
    void whatsappWebCreateSkipsProbe() {
        login();
        var agentId = seedAgent("wb-web-noprobe");
        // Install a probe that would FAIL if called — WHATSAPP_WEB must never call it.
        WhatsAppCloudApiProbe.installForTest((_, _) -> {
            throw new AssertionError("WhatsApp-Web create must not probe the Graph API");
        });
        var response = POST("/api/channels/whatsapp/bindings", "application/json",
                "{\"transport\": \"WHATSAPP_WEB\", \"agentId\": %d}".formatted(agentId));
        assertIsOk(response);
    }

    @Test
    void updateReProbesWhenAccessTokenChanges() {
        login();
        var agentId = seedAgent("wb-upd-reprobe");
        var bindingId = seedCloudBinding(agentId, "phone-reprobe");
        WhatsAppCloudApiProbe.installForTest((_, _) ->
                new WhatsAppCloudApiProbe.Failed("token revoked"));
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"accessToken\": \"new-bad-token\"}");
        assertEquals(422, response.status.intValue(),
                "changing the access token must re-probe and reject on failure");
    }

    @Test
    void updateUnrelatedFieldDoesNotReProbe() {
        login();
        var agentId = seedAgent("wb-upd-noprobe");
        var bindingId = seedCloudBinding(agentId, "phone-noprobe");
        // A probe that fails if called — toggling enabled must not re-probe.
        WhatsAppCloudApiProbe.installForTest((_, _) -> {
            throw new AssertionError("an unrelated update must not re-probe");
        });
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"enabled\": false}");
        assertIsOk(response);
    }

    // ===== JF-1118: a switch to the Cloud API needs credentials and passes the probe =====

    private static final String CLOUD_API_NEEDS_CREDENTIALS =
            "The Cloud API transport requires a phone number id and an access token";

    /** A disabled WhatsApp-Web binding still holding the credentials and identity of its Cloud API days. */
    private Long seedWebBindingWithStoredCredentials(Long agentId) {
        return Tx.run(() -> {
            var b = new WhatsAppBinding();
            b.agent = Agent.findById(agentId);
            b.transport = WhatsAppTransport.WHATSAPP_WEB;
            b.phoneNumberId = "phone-stored";
            b.accessToken = "stored-access-token";
            b.verifiedName = "Old Biz";
            b.enabled = false;
            b.save();
            return b.id;
        });
    }

    /** Installs a probe answering {@code result} and returns the (phoneNumberId, accessToken) of each call. */
    private static List<List<String>> recordProbeCalls(WhatsAppCloudApiProbe.Result result) {
        var calls = new CopyOnWriteArrayList<List<String>>();
        WhatsAppCloudApiProbe.installForTest((phoneNumberId, accessToken) -> {
            calls.add(List.of(phoneNumberId, accessToken));
            return result;
        });
        return calls;
    }

    private static List<String> storedRow(Long id) {
        return Tx.run(() -> {
            WhatsAppBinding b = WhatsAppBinding.findById(id);
            return List.of(b.transport.name(), Objects.toString(b.phoneNumberId),
                    Objects.toString(b.accessToken), Objects.toString(b.verifiedName), String.valueOf(b.enabled));
        });
    }

    private static String text(JsonObject obj, String key) {
        var el = obj.get(key);
        return el == null || el.isJsonNull() ? "null" : el.getAsString();
    }

    private static List<String> statusCodeAndMessage(Http.Response response) {
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        return List.of(String.valueOf(response.status), text(body, "code"), text(body, "message"));
    }

    @Test
    void switchingAWebBindingToCloudApiWithoutCredentialsIsRefused() {
        login();
        var id = seedDisabledWebBinding(seedAgent("wb-switch-no-creds"));
        var calls = recordProbeCalls(new WhatsAppCloudApiProbe.Verified("Test Biz", "+1 555-0000"));

        var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"transport\": \"CLOUD_API\"}");

        assertEquals(List.of("400", "invalid_request", CLOUD_API_NEEDS_CREDENTIALS), statusCodeAndMessage(response));
        assertEquals(List.of("WHATSAPP_WEB", "null", "null", "null", "false"), storedRow(id));
        assertEquals(List.of(), calls);
    }

    @Test
    void switchingAWebBindingToCloudApiWithOnlyOneCredentialIsRefused() {
        login();
        var id = seedDisabledWebBinding(seedAgent("wb-switch-one-cred"));
        var calls = recordProbeCalls(new WhatsAppCloudApiProbe.Verified("Test Biz", "+1 555-0000"));

        for (var body : new String[] {
                "{\"transport\": \"CLOUD_API\", \"phoneNumberId\": \"phone-only\"}",
                "{\"transport\": \"CLOUD_API\", \"accessToken\": \"token-only\"}"}) {
            var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json", body);

            assertEquals(List.of("400", "invalid_request", CLOUD_API_NEEDS_CREDENTIALS),
                    statusCodeAndMessage(response), body);
            assertEquals(List.of("WHATSAPP_WEB", "null", "null", "null", "false"), storedRow(id), body);
        }
        assertEquals(List.of(), calls);
    }

    @Test
    void switchingAWebBindingToCloudApiWithTypedCredentialsProbesThemAndSaves() {
        login();
        var id = seedDisabledWebBinding(seedAgent("wb-switch-typed"));
        var calls = recordProbeCalls(new WhatsAppCloudApiProbe.Verified("Acme Corp", "+1 555-0100"));

        var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"transport\": \"CLOUD_API\", \"phoneNumberId\": \"phone-typed\", \"accessToken\": \"typed-token\"}");

        assertIsOk(response);
        assertEquals(List.of("CLOUD_API", "phone-typed", "typed-token", "Acme Corp", "false"), storedRow(id));
        assertEquals(List.of(List.of("phone-typed", "typed-token")), calls);
    }

    @Test
    void switchingBackToCloudApiProbesTheStoredCredentialsAndARejectionChangesNothing() {
        login();
        var id = seedWebBindingWithStoredCredentials(seedAgent("wb-switch-stored-fail"));
        var calls = recordProbeCalls(new WhatsAppCloudApiProbe.Failed("token revoked"));

        var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"transport\": \"CLOUD_API\"}");

        assertEquals(List.of("422", "cloud_api_verification_failed",
                        "WhatsApp Cloud-API verification failed: token revoked"),
                statusCodeAndMessage(response));
        assertEquals(List.of("WHATSAPP_WEB", "phone-stored", "stored-access-token", "Old Biz", "false"),
                storedRow(id));
        assertEquals(List.of(List.of("phone-stored", "stored-access-token")), calls);
    }

    @Test
    void switchingBackToCloudApiProbesTheStoredCredentialsAndCachesTheVerifiedIdentity() {
        login();
        var id = seedWebBindingWithStoredCredentials(seedAgent("wb-switch-stored-ok"));
        var calls = recordProbeCalls(new WhatsAppCloudApiProbe.Verified("Acme Corp", "+1 555-0100"));

        var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"transport\": \"CLOUD_API\"}");

        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("CLOUD_API", "Acme Corp", "+1 555-0100"), List.of(text(obj, "transport"),
                text(obj, "verifiedName"), text(obj, "displayPhoneNumber")));
        assertEquals(List.of("CLOUD_API", "phone-stored", "stored-access-token", "Acme Corp", "false"),
                storedRow(id));
        assertEquals(List.of(List.of("phone-stored", "stored-access-token")), calls);
    }

    @Test
    void switchingACloudBindingToWhatsAppWebDoesNotProbe() {
        login();
        var id = seedCloudBinding(seedAgent("wb-switch-to-web"), "phone-to-web");
        var calls = recordProbeCalls(new WhatsAppCloudApiProbe.Failed("must not be called"));

        // Disabled, so the reconcile after the save opens no real WhatsApp Web session.
        var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"transport\": \"WHATSAPP_WEB\", \"enabled\": false}");

        assertIsOk(response);
        assertEquals(List.of("WHATSAPP_WEB", "phone-to-web", "seed-access-token", "null", "false"), storedRow(id));
        assertEquals(List.of(), calls);
    }

    @Test
    void anEditKeepingTheCloudTransportAndCredentialsDoesNotProbe() {
        login();
        var agentId = seedAgent("wb-keep-cloud");
        var id = seedCloudBinding(agentId, "phone-keep-cloud");
        var calls = recordProbeCalls(new WhatsAppCloudApiProbe.Failed("must not be called"));

        // The Edit dialog always sends the transport, so an unchanged one must not count as a switch.
        var response = PUT("/api/channels/whatsapp/bindings/" + id, "application/json",
                "{\"agentId\": %d, \"transport\": \"CLOUD_API\", \"enabled\": false}".formatted(agentId));

        assertIsOk(response);
        assertEquals(List.of("CLOUD_API", "phone-keep-cloud", "seed-access-token", "null", "false"), storedRow(id));
        assertEquals(List.of(), calls);
    }

    // ===== Delete =====

    @Test
    void deleteRemovesBinding() {
        login();
        var agentId = seedAgent("wb-delete");
        var bindingId = seedCloudBinding(agentId, "phone-delete");
        var response = DELETE("/api/channels/whatsapp/bindings/" + bindingId);
        assertIsOk(response);
        assertEquals("[]", getContent(GET("/api/channels/whatsapp/bindings")).trim());
    }

    @Test
    void deleteReturns404ForUnknownBinding() {
        login();
        assertEquals(404, DELETE("/api/channels/whatsapp/bindings/9999999").status.intValue());
    }

    // ===== JCLAW-707: update 404/blank-body, the 1:1 agent-reassignment invariant,
    // phoneNumberId clearing, and the phone-number-change re-probe branches =====

    @Test
    void updateReturns404ForUnknownBinding() {
        login();
        assertEquals(404, PUT("/api/channels/whatsapp/bindings/9999999",
                "application/json", "{}").status.intValue());
    }

    @Test
    void updateRejectsBlankBody() {
        login();
        var agentId = seedAgent("wb-upd-blank");
        var bindingId = seedCloudBinding(agentId, "phone-upd-blank");
        assertEquals(400, PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "").status.intValue());
    }

    @Test
    void updateReassignToAgentAlreadyBoundReturns409() {
        // 1:1 privacy invariant on update: agent A already owns a binding, so
        // re-pointing binding B onto agent A is a 409.
        login();
        var agentA = seedAgent("wb-reassign-a");
        seedCloudBinding(agentA, "phone-ra");
        var agentB = seedAgent("wb-reassign-b");
        var bindingB = seedCloudBinding(agentB, "phone-rb");
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingB,
                "application/json", "{\"agentId\": %d}".formatted(agentA));
        assertAgentAlreadyBound(response);
    }

    @Test
    void updateReassignToUnknownAgentReturns400() {
        login();
        var agentId = seedAgent("wb-reassign-unknown");
        var bindingId = seedCloudBinding(agentId, "phone-ru");
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"agentId\": 9999999}");
        assertEquals(400, response.status.intValue());
    }

    @Test
    void updateReassignToItselfSucceeds() {
        // Reassigning a binding to its own agent must not trip the 1:1 conflict
        // (the guard filters by agent-matches AND id != current).
        login();
        var agentId = seedAgent("wb-reassign-self");
        var bindingId = seedCloudBinding(agentId, "phone-rs");
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"agentId\": %d}".formatted(agentId));
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(agentId.longValue(), obj.get("agentId").getAsLong());
    }

    @Test
    void updateReassignToDifferentUnboundAgentSucceeds() {
        login();
        var agentA = seedAgent("wb-reassign-from");
        var bindingId = seedCloudBinding(agentA, "phone-rf");
        var agentB = seedAgent("wb-reassign-to");
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"agentId\": %d}".formatted(agentB));
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("wb-reassign-to", obj.get("agentName").getAsString());
    }

    @Test
    void updateClearsPhoneNumberIdToNull() {
        // A present-but-blank phoneNumberId clears the identifier; the credential
        // re-probe is a no-op once phoneNumberId is absent (helper returns true).
        login();
        var agentId = seedAgent("wb-clear-phone");
        var bindingId = seedCloudBinding(agentId, "phone-to-clear");
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"phoneNumberId\": \"\"}");
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertTrue(obj.get("phoneNumberId").isJsonNull(),
                "a present-but-blank phoneNumberId must clear the stored value");
    }

    @Test
    void updateReProbesWhenPhoneNumberIdChangesAndRejectsFailure() {
        login();
        var agentId = seedAgent("wb-phone-reprobe-fail");
        var bindingId = seedCloudBinding(agentId, "phone-orig");
        WhatsAppCloudApiProbe.installForTest((_, _) ->
                new WhatsAppCloudApiProbe.Failed("number not registered"));
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"phoneNumberId\": \"phone-changed\"}");
        assertEquals(422, response.status.intValue(),
                "changing the phone number id must re-probe and reject on failure");
        assertTrue(getContent(response).contains("number not registered"),
                "the 422 body must surface the probe reason: " + getContent(response));
    }

    @Test
    void updateReProbesWhenPhoneNumberIdChangesAndCachesVerifiedIdentity() {
        login();
        var agentId = seedAgent("wb-phone-reprobe-ok");
        var bindingId = seedCloudBinding(agentId, "phone-before");
        WhatsAppCloudApiProbe.installForTest((_, _) ->
                new WhatsAppCloudApiProbe.Verified("Renamed Biz", "+1 555-0199"));
        var response = PUT("/api/channels/whatsapp/bindings/" + bindingId,
                "application/json", "{\"phoneNumberId\": \"phone-after\"}");
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("phone-after", obj.get("phoneNumberId").getAsString());
        assertEquals("Renamed Biz", obj.get("verifiedName").getAsString(),
                "a successful re-probe must cache the new verified name");
        assertEquals("+1 555-0199", obj.get("displayPhoneNumber").getAsString());
    }

    @Test
    void templateFieldsRoundTripOnCreateAndClearOnUpdate() {
        login();
        var agentId = seedAgent("wb-template");
        var createBody = """
                {"transport": "CLOUD_API", "phoneNumberId": "phone-tmpl",
                 "accessToken": "tok", "templateName": "welcome",
                 "templateLanguage": "en_US", "agentId": %d}
                """.formatted(agentId);
        var created = POST("/api/channels/whatsapp/bindings", "application/json", createBody);
        assertIsOk(created);
        var createdObj = JsonParser.parseString(getContent(created)).getAsJsonObject();
        assertEquals("welcome", createdObj.get("templateName").getAsString());
        assertEquals("en_US", createdObj.get("templateLanguage").getAsString());
        var id = createdObj.get("id").getAsLong();

        // templateName is plain config (present key replaces, including clearing to null).
        var cleared = PUT("/api/channels/whatsapp/bindings/" + id,
                "application/json", "{\"templateName\": \"\"}");
        assertIsOk(cleared);
        var clearedObj = JsonParser.parseString(getContent(cleared)).getAsJsonObject();
        assertTrue(clearedObj.get("templateName").isJsonNull(),
                "a present-but-blank templateName must clear the stored value");
        assertEquals("en_US", clearedObj.get("templateLanguage").getAsString(),
                "clearing templateName must leave templateLanguage untouched");
    }
}
