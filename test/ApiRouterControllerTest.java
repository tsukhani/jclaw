import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.ApiRouterController.CloudUsageResponse;
import controllers.ApiRouterController.UsageBucket;
import llm.ProviderRegistry;
import llm.routing.ClassifierHealth;
import llm.routing.ModelRouter;
import llm.routing.RouterPolicy;
import llm.routing.SubscriptionUsage;
import llm.routing.SubscriptionUsage.Bucket;
import llm.routing.SubscriptionUsage.Credit;
import llm.routing.SubscriptionUsage.Group;
import llm.routing.SubscriptionUsage.History;
import llm.routing.SubscriptionUsage.Range;
import llm.routing.SubscriptionUsage.Snapshot;
import llm.routing.TaskClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.FunctionalTest;
import services.ConfigService;
import services.NotificationBus;
import services.TimezoneResolver;
import services.Tx;
import services.decision.JevApi;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * JCLAW-1449: {@code GET /api/router/usage/ollama-cloud}. Only the refusals go over HTTP: a valid
 * range reads ollama.com with whatever {@code ollama-cloud} key is set, and a Play
 * request thread is out of reach of a canned transport. {@code SubscriptionUsageTest} covers the read.
 * JF-1238: {@code GET /api/router/status} answers a seeded reading, which it serves without a read.
 * JF-1355: and a credit plan's reading with the share of its included credit used.
 * JF-1390: and when charging in dollars began within its credit period, with the zone Chat Cost names it in.
 */
class ApiRouterControllerTest extends FunctionalTest {

    private static final String TEST_PASSWORD = "testpass-123";

    @BeforeEach
    void login() {
        AuthFixture.seedAdminPassword(TEST_PASSWORD);
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"%s\"}".formatted(TEST_PASSWORD)));
    }

    @AfterEach
    void logout() {
        AuthFixture.clearAdminPassword();
    }

    private JsonElement statusAlert() {
        var response = GET("/api/router/status");
        assertIsOk(response);
        var alert = JsonParser.parseString(getContent(response)).getAsJsonObject().get("classifierAlert");
        return alert == null ? JsonNull.INSTANCE : alert;
    }

    @Test
    void theStatusCarriesTheClassifiersAlertOnlyOnceItHasFailedThreeTurnsInARow() {
        var classifier = "arc-" + UUID.randomUUID().toString().substring(0, 8);
        Tx.run(() -> {
            ConfigService.set(RouterPolicy.CLASSIFIER_PROVIDER, classifier);
            ConfigService.set(RouterPolicy.CLASSIFIER_MODEL, "m");
            return null;
        });
        try {
            ClassifierHealth.failed(classifier + "/m", "first");
            ClassifierHealth.failed(classifier + "/m", "second");
            assertEquals(JsonNull.INSTANCE, statusAlert());

            ClassifierHealth.failed(classifier + "/m", "HTTP 410 from ollama-cloud: gone");
            var alert = ClassifierHealth.alertFor(classifier + "/m");
            var expected = new JsonObject();
            expected.addProperty("classifier", classifier + "/m");
            expected.addProperty("consecutiveFailures", 3);
            expected.addProperty("since", alert.since());
            expected.addProperty("lastError", "HTTP 410 from ollama-cloud: gone");
            assertEquals(expected, statusAlert());

            ClassifierHealth.succeeded(classifier + "/m");
            assertEquals(JsonNull.INSTANCE, statusAlert());
        } finally {
            Tx.run(() -> {
                ConfigService.delete(RouterPolicy.CLASSIFIER_MODEL);
                ConfigService.delete(RouterPolicy.CLASSIFIER_PROVIDER);
                return null;
            });
        }
    }

    @Test
    void savingAndClearingTheClassifierInSettingsTellsClientsTheAlertOfTheClassifierNowRouting() {
        var jev = RouterPolicy.JEV + "/" + JevApi.MODEL;
        var heard = new CopyOnWriteArrayList<Map<String, Object>>();
        var off = NotificationBus.subscribeEvents((type, data) -> {
            if (ClassifierHealth.BUS_EVENT.equals(type)) heard.add(data);
        });
        try {
            assertIsOk(POST("/api/config", "application/json",
                    "{\"key\":\"" + RouterPolicy.CLASSIFIER_PROVIDER + "\",\"value\":\"" + RouterPolicy.JEV + "\"}"));
            assertIsOk(POST("/api/config", "application/json",
                    "{\"key\":\"" + RouterPolicy.CLASSIFIER_MODEL + "\",\"value\":\"" + JevApi.MODEL + "\"}"));
            assertIsOk(DELETE("/api/config/" + RouterPolicy.CLASSIFIER_MODEL));
            // A request's transaction can commit after its response is written, and the event waits for that commit.
            AwaitFixture.await().untilAsserted(() -> assertEquals(
                    List.of(Map.of(), Map.of("classifier", jev), Map.of()), heard,
                    "a provider alone routes nothing, the pair routes as JEV, and clearing the model routes nothing again"));
        } finally {
            off.run();
            Tx.run(() -> {
                ConfigService.delete(RouterPolicy.CLASSIFIER_MODEL);
                ConfigService.delete(RouterPolicy.CLASSIFIER_PROVIDER);
                return null;
            });
        }
    }

    @Test
    void aRangeOllamaWouldRefuseIsA400() {
        for (var url : List.of("/api/router/usage/ollama-cloud", "/api/router/usage/ollama-cloud?range=1h",
                "/api/router/usage/ollama-cloud?range=7D")) {
            var response = GET(url);
            assertStatus(400, response);
            assertTrue(getContent(response).contains("range must be 24h, 7d, or 30d"), () -> url + ": " + getContent(response));
        }
    }

    @Test
    void noReadingIsAnEmptySnapshotForTheRequestedRange() {
        var view = CloudUsageResponse.of("ollama-cloud", Range.MONTH, null);
        assertEquals(new CloudUsageResponse("ollama-cloud", "30d", 0, List.of(), List.of(), 0, null), view);
    }

    @Test
    void aReadingCarriesItsRangeTotalBucketsGroupsAndFetchTime() {
        var fetchedAt = Instant.parse("2026-10-15T13:17:00Z");
        var glm = new Group("glm-5.4", 7, 0.02);
        var snapshot = new Snapshot(Map.of(), Map.of(), null, new History("24h", 9, List.of(
                new Bucket(Instant.parse("2026-10-15T11:00:00Z"), Instant.parse("2026-10-15T12:00:00Z"), 7, false, List.of(glm)),
                new Bucket(Instant.parse("2026-10-15T12:00:00Z"), Instant.parse("2026-10-15T12:30:00Z"), 2, true, List.of())),
                List.of(glm), 2), fetchedAt);
        var view = CloudUsageResponse.of("ollama-cloud", Range.DAY, snapshot);
        assertEquals(new CloudUsageResponse("ollama-cloud", "24h", 9, List.of(
                new UsageBucket("2026-10-15T11:00:00Z", "2026-10-15T12:00:00Z", 7, false, List.of(glm)),
                new UsageBucket("2026-10-15T12:00:00Z", "2026-10-15T12:30:00Z", 2, true, List.of())),
                List.of(glm), 2, "2026-10-15T13:17:00Z"), view);
    }

    @Test
    void theStatusMarksTheProvidersTheRouterListsAndAddsTheOthersWithAUsageSourceWithTheirResetsAndCredit() {
        var routed = "arc-r-" + UUID.randomUUID().toString().substring(0, 8);
        var onOllama = "arc-oc-" + UUID.randomUUID().toString().substring(0, 8);
        var elsewhere = "arc-x-" + UUID.randomUUID().toString().substring(0, 8);
        register(routed, "https://ollama.com/v1");
        register(onOllama, "https://ollama.com/v1");
        register(elsewhere, "https://llm.example.invalid/v1");
        var chatList = RouterPolicy.modelsKey(TaskClass.CHAT);
        var previousList = Tx.run(() -> ConfigService.get(chatList));
        Tx.run(() -> {
            ConfigService.set(chatList, "[{\"provider\":\"" + routed + "\",\"model\":\"m1\"}]");
            return null;
        });
        try {
            var reading = new Snapshot(Map.of("session", 0.454, "weekly", 0.753),
                    Map.of("session", Instant.parse("2026-12-17T19:30:00Z"), "weekly", Instant.parse("2026-12-21T00:00:00Z")),
                    new Credit(null, null, null, null, 0.0), null, Instant.parse("2026-12-18T09:00:00Z"));
            SubscriptionUsage.putSnapshotForTest(routed, reading);
            SubscriptionUsage.putSnapshotForTest(onOllama, reading);
            var response = GET("/api/router/status");
            assertIsOk(response);
            var providers = JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("providers");
            var byName = new HashMap<String, JsonElement>();
            providers.forEach(p -> byName.put(p.getAsJsonObject().get("provider").getAsString(), p));

            assertEquals(entry(routed, true), byName.get(routed));
            assertEquals(entry(onOllama, false), byName.get(onOllama));
            assertFalse(byName.containsKey(elsewhere), () -> "a provider off ollama.com on no list is not listed: " + byName.keySet());
        } finally {
            Tx.run(() -> {
                if (previousList == null) ConfigService.delete(chatList); else ConfigService.set(chatList, previousList);
                return null;
            });
            unregister(routed);
            unregister(onOllama);
            unregister(elsewhere);
        }
    }

    @Test
    void aCreditPlansStatusCarriesTheShareOfItsIncludedCreditTheGuardReads() {
        var name = "arc-cr-" + UUID.randomUUID().toString().substring(0, 8);
        register(name, "https://ollama.com/v1");
        try {
            SubscriptionUsage.putSnapshotForTest(name, new Snapshot(Map.of(), Map.of(),
                    new Credit(60.0, 300.0, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"), 25.0),
                    null, Instant.parse("2026-12-22T09:00:00Z")));
            var response = GET("/api/router/status");
            assertIsOk(response);
            var entry = JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("providers")
                    .asList().stream().filter(p -> p.getAsJsonObject().get("provider").getAsString().equals(name))
                    .findFirst().orElseThrow();
            assertEquals(JsonParser.parseString("""
                    {"provider":"%s","prepaid":%s,"usageSource":true,"listed":false,"windows":{},"resetsAt":{},
                     "credit":{"includedUsd":60.0,"allowanceUsd":300.0,"periodFrom":"2026-12-01T00:00:00Z",
                               "periodUntil":"2027-01-01T00:00:00Z","purchasedUsd":25.0},
                     "creditChargedFrom":null,"creditUsed":0.8,"fetchedAt":"2026-12-22T09:00:00Z"}""".formatted(name,
                    ModelRouter.isPrepaid(ProviderRegistry.get(name).config()))), entry);
        } finally {
            unregister(name);
        }
    }

    @Test
    void aCreditPlansStatusNamesWhenChargingBeganInItsPeriodAndTheZoneTimesAreShownIn() {
        var name = "arc-cf-" + UUID.randomUUID().toString().substring(0, 8);
        var chargedFromKey = SubscriptionUsage.chargedFromKey(name);
        var appZone = Tx.run(() -> ConfigService.get(TimezoneResolver.APP_CONFIG_KEY));
        register(name, "https://ollama.com/v1");
        try {
            Tx.run(() -> ConfigService.set(TimezoneResolver.APP_CONFIG_KEY, "America/New_York"));
            Tx.run(() -> ConfigService.set(chargedFromKey,
                    "{\"periodFrom\":\"2026-12-17T11:15:41Z\",\"chargedFrom\":\"2026-12-22T03:00:00Z\"}"));
            var credit = new Credit(291.95683, 300.0, Instant.parse("2026-12-17T11:15:41Z"),
                    Instant.parse("2027-01-17T11:15:41Z"), 0.0);
            SubscriptionUsage.putSnapshotForTest(name, new Snapshot(Map.of(), Map.of(), credit, null,
                    Instant.parse("2026-12-22T14:16:20Z")));

            var status = JsonParser.parseString(getContent(GET("/api/router/status"))).getAsJsonObject();
            assertEquals("2026-12-22T03:00:00Z", providerEntry(status, name).get("creditChargedFrom").getAsString());
            assertEquals("America/New_York", status.get("timezone").getAsString());

            SubscriptionUsage.putSnapshotForTest(name, new Snapshot(Map.of(), Map.of(), new Credit(300.0, 300.0,
                    Instant.parse("2027-01-17T11:15:41Z"), Instant.parse("2027-02-17T11:15:41Z"), 0.0), null,
                    Instant.parse("2027-01-17T12:00:00Z")));
            var nextPeriod = JsonParser.parseString(getContent(GET("/api/router/status"))).getAsJsonObject();
            assertEquals(JsonNull.INSTANCE, providerEntry(nextPeriod, name).get("creditChargedFrom"),
                    "the record is last period's");
        } finally {
            Tx.run(() -> {
                ConfigService.delete(chargedFromKey);
                if (appZone == null) ConfigService.delete(TimezoneResolver.APP_CONFIG_KEY);
                else ConfigService.set(TimezoneResolver.APP_CONFIG_KEY, appZone);
            });
            unregister(name);
        }
    }

    private static JsonObject providerEntry(JsonObject status, String provider) {
        return status.getAsJsonArray("providers").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(p -> p.get("provider").getAsString().equals(provider)).findFirst().orElseThrow();
    }

    private static JsonElement entry(String provider, boolean listed) {
        return JsonParser.parseString("""
                {"provider":"%s","prepaid":%s,"usageSource":true,"listed":%s,"windows":{"session":0.454,"weekly":0.753},
                 "resetsAt":{"session":"2026-12-17T19:30:00Z","weekly":"2026-12-21T00:00:00Z"},
                 "credit":{"includedUsd":null,"allowanceUsd":null,"periodFrom":null,"periodUntil":null,"purchasedUsd":0.0},
                 "creditChargedFrom":null,"creditUsed":null,"fetchedAt":"2026-12-18T09:00:00Z"}""".formatted(provider,
                ModelRouter.isPrepaid(ProviderRegistry.get(provider).config()), listed));
    }

    private static void register(String name, String baseUrl) {
        Tx.run(() -> {
            ConfigService.set("provider." + name + ".baseUrl", baseUrl);
            ConfigService.set("provider." + name + ".apiKey", "fake-key");
            ConfigService.set("provider." + name + ".models", "[{\"id\":\"m1\"}]");
            return null;
        });
        for (var i = 0; i < 50 && ProviderRegistry.get(name) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(name), name + " is registered");
    }

    private static void unregister(String name) {
        Tx.run(() -> {
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) ConfigService.delete("provider." + name + suffix);
            return null;
        });
        ProviderRegistry.refresh();
        SubscriptionUsage.clearForTest(name);
    }
}
