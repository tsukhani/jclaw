import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.InternalApiTokenService;
import services.JavaRuntimePatchCheck;
import services.JavaRuntimeService;
import services.NotificationBus;
import services.RestartService;
import services.SystemEventDelivery;
import services.SystemEvents;
import services.Tx;
import services.UpgradeService;
import utils.AppClock;
import utils.RestartNarrator;
import utils.TestJvm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static utils.GsonHolder.GSON;

/**
 * The restart, upgrade and Java runtime endpoints. Every test here installs the
 * matching {@code spawnerForTest} first — without it a POST would hand off for
 * real and reboot (or replace) the tree the suite is running from. The Java
 * runtime's catalog answer is pinned too, so no GET reaches Azul.
 */
class ApiSystemControllerTest extends FunctionalTest {

    private final ArrayList<RestartService.Plan> spawned = new ArrayList<>();
    private final ArrayList<UpgradeService.Plan> upgrades = new ArrayList<>();
    private final CopyOnWriteArrayList<JavaRuntimeService.Release> stagings = new CopyOnWriteArrayList<>();

    @TempDir Path tmp;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        // An earlier class in this JVM may have published one.
        SystemEventDelivery.forgetPublishedForTest();
        AuthFixture.seedAdminPassword("changeme");
        spawned.clear();
        upgrades.clear();
        RestartService.spawnerForTest = spawned::add;
        UpgradeService.spawnerForTest = upgrades::add;
        stagings.clear();
        JavaRuntimeService.setLatestForTest(release("25.0.5"));
        clearAotFiles();
    }

    private static void clearAotFiles() {
        try {
            Files.deleteIfExists(RestartService.aotDir().resolve("aot-cache.off"));
            Files.deleteIfExists(RestartService.aotDir().resolve("aot-cache.status"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterEach
    void clearRestartStatusAndSeams() throws IOException {
        try {
            Files.deleteIfExists(RestartService.statusFile());
            Files.deleteIfExists(SystemEvents.file());
        } finally {
            chats.forEach(ConversationQueue::forgetForTest);
            chats.clear();
            SystemEventDelivery.forgetPublishedForTest();
            RestartService.spawnerForTest = null;
            RestartService.resetHandOffForTest();
            UpgradeService.spawnerForTest = null;
            UpgradeService.latestVersionForTest = null;
            UpgradeService.latestNotesForTest = null;
            JavaRuntimeService.setLatestForTest(null);
            JavaRuntimeService.setEnvironmentForTest(null);
            JavaRuntimeService.setStagerForTest(null);
        }
    }

    private void login() {
        var response = POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """);
        assertIsOk(response);
    }

    // --- Auth gate ---

    @Test
    void preflightRequiresAuth() {
        assertEquals(401, GET("/api/system/restart").status.intValue());
    }

    @Test
    void restartRequiresAuth() {
        assertEquals(401, POST("/api/system/restart", "application/json", "{}").status.intValue());
        // An unauthenticated caller must not even reach the handoff.
        assertEquals(0, spawned.size());
    }

    // --- Preflight ---

    @Test
    void preflightReportsAvailabilityAndInFlightWorkWithoutRestarting() {
        login();
        var response = GET("/api/system/restart");
        assertIsOk(response);

        var body = getContent(response);
        assertTrue(body.contains("\"available\":true"));
        assertTrue(body.contains("\"runningTasks\":0"));
        assertTrue(body.contains("\"activeSubagentRuns\":0"));
        assertTrue(body.contains("\"mayRebuild\":" + RestartService.plan().mayRebuild()), body);
        // GET is a preflight; it must never hand off.
        assertEquals(0, spawned.size());
    }

    // --- Restart ---

    @Test
    void restartAcksWith202AndHandsOffExactlyOnce() {
        login();
        var response = POST("/api/system/restart", "application/json", "{}");

        // 202, not 200: the reboot is accepted, not completed. This also pins
        // the bug where the success render sat inside a catch-all — Play's
        // RenderJson is a RuntimeException, so the handler caught its own
        // result and answered 500.
        assertEquals(202, response.status.intValue());
        var body = json(response);
        assertEquals("ok", body.get("status").getAsString());
        assertEquals(expectedNote(body.get("mode").getAsString(), false), body.get("note").getAsString());
        assertEquals(RestartService.plan().mayRebuild(), body.get("mayRebuild").getAsBoolean());
        assertEquals(1, spawned.size());
        assertTrue(spawned.getFirst().command().contains("restart"));
        assertEquals(List.of("--backend-port", Play.configuration.getProperty("http.port")),
                spawned.getFirst().command().subList(1, 3));
        assertEquals(List.of("restart by the operator in no conversation"), described(SystemEvents.allForTest()),
                "the next boot tells the operator's direct messages alone");
    }

    // --- AOT cache switch ---

    @Test
    void theAotCacheSwitchRequiresAuth() {
        assertEquals(401, POST("/api/system/aot-cache", "application/json", "{\"enabled\": false}").status.intValue());
        assertFalse(Files.exists(RestartService.aotDir().resolve("aot-cache.off")));
    }

    @Test
    void theAotCacheSwitchIsOnUntilSwitchedOffAndOnlyEverTouchesTheTestDirectory() {
        // A test JVM shares the checkout's data/, which the live instance's jclaw.sh reads, with the others.
        assertEquals(Path.of("data", "aot-test", TestJvm.number()),
                Play.applicationPath.toPath().relativize(RestartService.aotDir()));
        login();
        assertTrue(getContent(GET("/api/system/restart")).contains("\"aotCacheEnabled\":true"));

        var off = POST("/api/system/aot-cache", "application/json", "{\"enabled\": false}");
        assertIsOk(off);
        assertTrue(getContent(off).contains("\"enabled\":false"));
        assertTrue(Files.exists(RestartService.aotDir().resolve("aot-cache.off")));
        assertTrue(getContent(GET("/api/system/restart")).contains("\"aotCacheEnabled\":false"));

        assertIsOk(POST("/api/system/aot-cache", "application/json", "{\"enabled\": true}"));
        assertFalse(Files.exists(RestartService.aotDir().resolve("aot-cache.off")));
        assertEquals(0, spawned.size());
    }

    @Test
    void theAotCacheSwitchRejectsAnythingButABoolean() {
        login();
        for (var body : new String[] {"{}", "{\"enabled\": \"no\"}", "{\"enabled\": 1}", "{\"enabled\": null}"}) {
            assertEquals(400, POST("/api/system/aot-cache", "application/json", body).status.intValue(), body);
        }
        assertFalse(Files.exists(RestartService.aotDir().resolve("aot-cache.off")));
    }

    @Test
    void preflightReportsWhatTheLastStartDidWithTheCache() throws Exception {
        login();
        assertTrue(getContent(GET("/api/system/restart")).contains("\"aotCacheEnabled\":true"));
        Files.createDirectories(RestartService.aotDir());
        Files.writeString(RestartService.aotDir().resolve("aot-cache.status"), "in use\n");
        var body = getContent(GET("/api/system/restart"));
        assertTrue(body.contains("\"aotCacheStatus\":\"in use\""), body);
        assertTrue(body.contains("\"aotCacheStatusAt\":\""), body);
    }

    @Test
    void preflightSaysWhetherThisInstanceRunsInAContainer() throws IOException {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", true));
        assertTrue(json(GET("/api/system/restart")).get("container").getAsBoolean());

        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", false));
        assertFalse(json(GET("/api/system/restart")).get("container").getAsBoolean());
        assertEquals(0, spawned.size());
    }

    // --- Upgrade ---

    @Test
    void upgradeEndpointsRequireAuth() {
        assertEquals(401, GET("/api/system/upgrade").status.intValue());
        assertEquals(401, GET("/api/system/upgrade/status").status.intValue());
        assertEquals(401, POST("/api/system/upgrade", "application/json", "{}").status.intValue());
        assertEquals(0, upgrades.size());
    }

    @Test
    void upgradePreflightReportsThisCheckoutCannotUpgradeItself() {
        login();
        UpgradeService.latestVersionForTest = "99.0.0";
        var response = GET("/api/system/upgrade");
        assertIsOk(response);

        // The suite runs from the repo, so this is the source-checkout branch.
        var body = getContent(response);
        assertTrue(body.contains("\"available\":false"), body);
        assertTrue(body.contains("git pull"), body);
        assertTrue(body.contains("\"currentVersion\""), body);
        assertEquals(0, upgrades.size());
    }

    @Test
    void upgradePreflightStillReportsTheNewestReleaseWhenItCannotAct() {
        login();
        UpgradeService.latestVersionForTest = "99.0.0";
        // An install that cannot upgrade itself still needs to know whether it is
        // behind — without this the panel can only recite the git-pull
        // instruction, including on a checkout that is already current.
        var body = getContent(GET("/api/system/upgrade"));
        assertTrue(body.contains("\"latestVersion\":\"99.0.0\""), body);
        assertTrue(body.contains("\"upgradeAvailable\":true"), body);
    }

    @Test
    void upgradePreflightCarriesTheNewestReleasesNotes() {
        login();
        UpgradeService.latestVersionForTest = "99.0.0";
        UpgradeService.latestNotesForTest = "### Fixes\n\n- **A fix.**";

        var body = getContent(GET("/api/system/upgrade"));
        assertTrue(body.contains("\"releaseNotes\":\"### Fixes\\n\\n- **A fix.**\""), body);
    }

    @Test
    void upgradeIsRefusedWith409OnAnInstallThatCannotUpgrade() {
        login();
        UpgradeService.latestVersionForTest = "99.0.0";

        var response = POST("/api/system/upgrade", "application/json", "{}");

        // 409, not 500: the app is untouched and still serving — this is a
        // refusal, not a half-applied upgrade.
        assertEquals(409, response.status.intValue());
        // The refusal has to happen before the handoff; a helper launched
        // against an unsupported install would already have stopped the app by
        // the time it worked that out.
        assertEquals(0, upgrades.size());
    }

    @Test
    void upgradeStatusIs204BeforeAnyUpgradeHasRun() {
        login();
        // The repo has no logs/upgrade-status.json, so the panel must be able to
        // tell "never upgraded" from "upgrade reported nothing".
        assertEquals(204, GET("/api/system/upgrade/status").status.intValue());
    }

    // --- Restart progress ---

    @Test
    void theNarratorAcceptsTheSessionJClawsLoginSetsAndRefusesTheOneABearerGets() {
        clearCookies();
        var login = POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """);
        assertIsOk(login);
        var secret = Play.secretKey.getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().toEpochMilli();
        var operator = login.cookies.get("PLAY_SESSION").value;
        assertTrue(RestartNarrator.operatorSession(List.of("PLAY_SESSION=" + operator), secret, now));

        clearCookies();
        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        // A route any agent may call: /api/system/restart refuses a bearer that names no agent (JF-292).
        var agent = GET(request, "/api/timezones");
        assertIsOk(agent);
        try {
            var cookie = agent.cookies.get("PLAY_SESSION");
            assertNotNull(cookie, "a bearer request is given the agent principal's session");
            assertFalse(RestartNarrator.operatorSession(List.of("PLAY_SESSION=" + cookie.value), secret, now));
        } finally {
            clearCookies();
        }
    }

    @Test
    void theNarratorReadsTheSessionKeysJClawWrites() throws Exception {
        assertEquals(constant("controllers.OperatorSession", "SESSION_ID"), RestartNarrator.SESSION_ID_KEY);
        assertEquals(constant("controllers.RequestPrincipal", "PRINCIPAL_KEY"), RestartNarrator.PRINCIPAL_KEY);
        assertEquals(constant("controllers.RequestPrincipal", "AGENT"), RestartNarrator.AGENT_PRINCIPAL);
        assertEquals(InternalApiTokenService.SYSTEM_OWNER, RestartNarrator.SYSTEM_OWNER);
        assertEquals(constant("play.mvc.Scope$Session", "TS_KEY"), RestartNarrator.EXPIRY_KEY);
    }

    // --- JF-350: the Main Agent restarts the instance through the API, and no other agent does ---

    @Test
    void mainRestartsTheInstanceFromAConversationAndIsToldJclawStopsOnceItsTurnEnds() {
        var main = mainWithAConversation();

        var resp = asAgent(() -> POST(agentRequest(main.agentId(), main.conversationId()), "/api/system/restart",
                "application/json", "{}"));

        assertEquals(202, resp.status.intValue());
        assertEquals(1, spawned.size(), "main's request hands the plan to the restart helper once");
        var body = json(resp);
        assertEquals(expectedNote(body.get("mode").getAsString(), true), body.get("note").getAsString());
        assertEquals(List.of("restart by agent main in conversation " + main.conversationId()),
                described(SystemEvents.allForTest()), "the next boot tells the conversation that asked");
    }

    @Test
    void mainIsRefusedTheRestartFromAScheduledTaskSinceTheRestartWouldCutOffItsOwnRun() {
        // A task fire runs on an unsaved conversation, so jclaw_api names none.
        var main = mainWithAConversation();

        var resp = asAgent(() -> POST(agentRequest(main.agentId(), null), "/api/system/restart",
                "application/json", "{}"));

        assertEquals(409, resp.status.intValue());
        assertEquals("A scheduled task can't restart JClaw: the restart cuts the task's own run off before it "
                + "finishes, and a run a restart cuts off does not run again. Ask for the restart in a "
                + "conversation instead.", json(resp).get("message").getAsString());
        assertEquals(0, spawned.size(), "a refused restart spawns nothing");
    }

    @Test
    void aCustomAgentIsRefusedTheRestartAndNothingIsSpawned() {
        var customId = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf350-custom-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            return agent.id;
        });

        var resp = asAgent(() -> POST(agentRequest(customId, null), "/api/system/restart", "application/json", "{}"));

        assertEquals(403, resp.status.intValue());
        var body = json(resp);
        assertEquals("agent_scope", body.get("code").getAsString());
        assertEquals("Only the operator or the main agent may restart the instance.", body.get("message").getAsString());
        assertEquals(0, spawned.size(), "a refused restart spawns nothing");
    }

    @Test
    void mainReadsTheRestartProgress() {
        var main = mainWithAConversation();

        var resp = asAgent(() -> GET(agentRequest(main.agentId(), main.conversationId()),
                "/api/system/restart/progress"));

        assertEquals(200, resp.status.intValue());
        var body = json(resp);
        assertEquals("jclaw", body.get("source").getAsString());
        assertEquals("none", body.get("state").getAsString(), "no restart brought this test JVM up");
        assertTrue(body.get("failure").isJsonNull());
        assertEquals(0, body.getAsJsonArray("steps").size());
    }

    // --- Live chats (JF-1751) ---

    @Test
    void aPreflightWithNoChatReplyingListsNoneAndNoRequestingChat() {
        login();
        var body = json(GET("/api/system/restart"));

        assertEquals(List.of(), liveIds(body));
        assertTrue(body.get("requestingConversation").isJsonNull());
        assertEquals(0, spawned.size());
    }

    @Test
    void aPreflightListsAChatStillReplyingWithItsNameChannelAndWhenItsTurnBegan() {
        var chat = chat("Trip plans");
        var gen = takeAt(chat, TOOK_AT);
        try {
            login();
            var body = json(GET("/api/system/restart"));

            var rows = body.getAsJsonArray("runningConversations");
            assertEquals(1, rows.size());
            var row = rows.get(0).getAsJsonObject();
            assertEquals(chat, row.get("id").getAsLong());
            assertEquals("Trip plans", row.get("name").getAsString());
            assertEquals("web", row.get("channel").getAsString());
            assertEquals("2026-12-30T10:15:00Z", row.get("runningSince").getAsString());
            assertEquals(0, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(chat, gen);
        }
    }

    @Test
    void anUntitledChatIsListedWithNoName() {
        var chat = chat(" ");
        var gen = takeAt(chat, TOOK_AT);
        try {
            login();
            var row = json(GET("/api/system/restart")).getAsJsonArray("runningConversations").get(0).getAsJsonObject();
            assertTrue(row.get("name").isJsonNull(), row.toString());
            assertEquals(0, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(chat, gen);
        }
    }

    @Test
    void aChatANoticeHoldsIsListedWithNoRunningSinceAndBlocksTheRestart() {
        var chat = chat("Trip plans");
        var gen = ConversationQueue.holdForNotice(chat);
        try {
            login();
            var rows = json(GET("/api/system/restart")).getAsJsonArray("runningConversations");
            assertEquals(1, rows.size());
            var row = rows.get(0).getAsJsonObject();
            assertEquals(chat, row.get("id").getAsLong());
            assertTrue(row.get("runningSince").isJsonNull(), row.toString());

            var resp = POST("/api/system/restart", "application/json", "{}");

            assertEquals(409, resp.status.intValue());
            var body = json(resp);
            assertEquals(refusalNaming("\"Trip plans\""), body.get("message").getAsString());
            assertEquals(List.of(chat), liveIds(body));
            assertEquals(0, spawned.size());
        } finally {
            ConversationQueue.handOn(chat, gen);
        }
    }

    @Test
    void aBusyIdWhoseConversationIsGoneIsNotListedAndDoesNotBlockTheRestart() {
        long gone = 987_654_321L;
        ConversationQueue.forgetForTest(gone);
        chats.add(gone);
        Agent agent = Tx.run(() -> {
            var found = Agent.findByName(Agent.MAIN_AGENT_NAME);
            return found != null ? found : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1");
        });
        var gen = ConversationQueue.tryAcquireOwnership(gone, new QueuedMessage("hi", "web", "admin", agent), null);
        try {
            login();
            assertEquals(List.of(), liveIds(json(GET("/api/system/restart"))));

            var resp = POST("/api/system/restart", "application/json", "{}");

            assertEquals(202, resp.status.intValue(), getContent(resp));
            assertEquals(1, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(gone, gen);
        }
    }

    @Test
    void aSubagentsChildConversationIsNotListedSinceItsRunIsCountedAlready() {
        var parent = chat("parent");
        var child = Tx.run(() -> {
            Conversation c = Conversation.findById(chat("child"));
            c.parentConversation = Conversation.findById(parent);
            c.save();
            return c.id;
        });
        var gen = takeAt(child, TOOK_AT);
        try {
            login();
            assertEquals(List.of(), liveIds(json(GET("/api/system/restart"))));
            assertEquals(0, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(child, gen);
        }
    }

    @Test
    void theOperatorsRestartIsRefusedWhileAChatIsReplyingAndNothingIsSpawned() {
        var chat = chat("Trip plans");
        var gen = takeAt(chat, TOOK_AT);
        try {
            login();
            for (var request : new String[] {"{}", ""}) {
                var resp = POST("/api/system/restart", "application/json", request);

                assertEquals(409, resp.status.intValue(), request);
                var body = json(resp);
                assertEquals("conflict", body.get("code").getAsString());
                assertEquals(refusalNaming("\"Trip plans\""), body.get("message").getAsString());
                assertEquals(List.of(chat), liveIds(body));
            }
            assertEquals(0, spawned.size(), "a refused restart spawns nothing");
        } finally {
            ConversationQueue.releaseOwnership(chat, gen);
        }
    }

    @Test
    void aRefusalNamesEveryUnconfirmedChatAndSaysWhichHasNoTitle() {
        var titled = chat("Trip plans");
        var untitled = chat(" ");
        var titledGen = takeAt(titled, TOOK_AT);
        var untitledGen = takeAt(untitled, TOOK_AT);
        try {
            login();
            var resp = POST("/api/system/restart", "application/json", "{}");

            assertEquals(409, resp.status.intValue());
            assertEquals(refusalNaming("\"Trip plans\", an untitled chat"), json(resp).get("message").getAsString());
            assertEquals(0, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(titled, titledGen);
            ConversationQueue.releaseOwnership(untitled, untitledGen);
        }
    }

    @Test
    void confirmingTheOneChatReplyingRestartsOverIt() {
        var chat = chat("Trip plans");
        var gen = takeAt(chat, TOOK_AT);
        try {
            login();
            var resp = POST("/api/system/restart", "application/json", confirming(chat));

            assertEquals(202, resp.status.intValue(), getContent(resp));
            assertEquals(1, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(chat, gen);
        }
    }

    @Test
    void confirmingOneOfTwoChatsReplyingIsRefusedListingBoth() {
        var first = chat("first");
        var second = chat("second");
        var firstGen = takeAt(first, TOOK_AT);
        var secondGen = takeAt(second, TOOK_AT);
        try {
            login();
            var resp = POST("/api/system/restart", "application/json", confirming(first));

            assertEquals(409, resp.status.intValue());
            var body = json(resp);
            assertEquals(refusalNaming("\"second\""), body.get("message").getAsString());
            assertEquals(List.of(first, second), liveIds(body));
            assertEquals(0, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(first, firstGen);
            ConversationQueue.releaseOwnership(second, secondGen);
        }
    }

    @Test
    void aConfirmedIdThatIsNotReplyingIsIgnored() {
        var chat = chat("Trip plans");
        var gen = takeAt(chat, TOOK_AT);
        try {
            login();
            var resp = POST("/api/system/restart", "application/json", confirming(chat, 999_999L));

            assertEquals(202, resp.status.intValue(), getContent(resp));
            assertEquals(1, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(chat, gen);
        }
    }

    @Test
    void confirmedIdsThatAreNotAnArrayOfIdsAreA400AndNothingIsSpawned() {
        login();
        for (var request : new String[] {
                "{\"confirmedConversationIds\": \"A\"}", "{\"confirmedConversationIds\": [\"x\"]}",
                "{\"confirmedConversationIds\": [\"5\"]}", "{\"confirmedConversationIds\": [1.5]}",
                "{\"confirmedConversationIds\": null}", "{\"confirmedConversationIds\": [null]}"}) {
            var resp = POST("/api/system/restart", "application/json", request);

            assertEquals(400, resp.status.intValue(), request);
            var body = json(resp);
            assertEquals("invalid_request", body.get("code").getAsString(), request);
            assertEquals("confirmedConversationIds must be an array of conversation ids.",
                    body.get("message").getAsString(), request);
        }
        assertEquals(0, spawned.size());
    }

    @Test
    void mainsOwnReplyingChatIsTheRequestingOneAndNeverBlocksItsRestart() {
        var main = mainWithAConversation();
        ConversationQueue.forgetForTest(main.conversationId());
        chats.add(main.conversationId());
        var gen = takeAt(main.conversationId(), TOOK_AT);
        try {
            var preflight = json(asAgent(() -> GET(agentRequest(main.agentId(), main.conversationId()),
                    "/api/system/restart")));
            assertEquals(List.of(), liveIds(preflight));
            var requesting = preflight.getAsJsonObject("requestingConversation");
            assertEquals(main.conversationId().longValue(), requesting.get("id").getAsLong());
            assertEquals("2026-12-30T10:15:00Z", requesting.get("runningSince").getAsString());

            var resp = asAgent(() -> POST(agentRequest(main.agentId(), main.conversationId()), "/api/system/restart",
                    "application/json", "{}"));

            assertEquals(202, resp.status.intValue(), getContent(resp));
            assertEquals(0, spawned.size(), "the restart waits for the turn that asked for it");
            ConversationQueue.releaseOwnership(main.conversationId(), gen);
            waitUntil(() -> spawned.size() == 1);
            assertEquals(1, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(main.conversationId(), gen);
        }
    }

    @Test
    void mainsRestartIsRefusedOverAnotherChatReplyingWhichAloneIsListed() {
        var main = mainWithAConversation();
        ConversationQueue.forgetForTest(main.conversationId());
        chats.add(main.conversationId());
        var other = chat("other");
        var ownGen = takeAt(main.conversationId(), TOOK_AT);
        var otherGen = takeAt(other, TOOK_AT);
        try {
            var resp = asAgent(() -> POST(agentRequest(main.agentId(), main.conversationId()), "/api/system/restart",
                    "application/json", "{}"));

            assertEquals(409, resp.status.intValue());
            var body = json(resp);
            assertEquals(refusalNaming("\"other\""), body.get("message").getAsString());
            assertEquals(List.of(other), liveIds(body));
            assertEquals(0, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(main.conversationId(), ownGen);
            ConversationQueue.releaseOwnership(other, otherGen);
        }
    }

    @Test
    void aScheduledTasksRestartIsRefusedForItsRunBeforeAnyChatIsLookedAt() {
        var main = mainWithAConversation();
        var other = chat("other");
        var gen = takeAt(other, TOOK_AT);
        try {
            var resp = asAgent(() -> POST(agentRequest(main.agentId(), null), "/api/system/restart",
                    "application/json", "{}"));

            assertEquals(409, resp.status.intValue());
            assertEquals("A scheduled task can't restart JClaw: the restart cuts the task's own run off before it "
                    + "finishes, and a run a restart cuts off does not run again. Ask for the restart in a "
                    + "conversation instead.", json(resp).get("message").getAsString());
            assertEquals(0, spawned.size());
        } finally {
            ConversationQueue.releaseOwnership(other, gen);
        }
    }

    // --- JClaw is back ---

    @Test
    void theJClawIsBackNoticeRefusesAnUnauthenticatedCaller() {
        assertEquals(401, GET("/api/system/back").status.intValue());
    }

    @Test
    void aTabThatOpensAfterTheJClawIsBackNoticeWentOutReadsItAndBeforeAnyWentOutReadsNone() throws Exception {
        login();
        var before = GET("/api/system/back");
        assertEquals(200, before.status.intValue());
        assertEquals("{\"systemBack\":null}", getContent(before));

        var event = SystemEvents.record(SystemEvents.Kind.RESTART, null, null, null);
        assertNotNull(event);
        var published = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_SYSTEM_BACK.equals(type)) published.add(GSON.toJson(data));
        });
        try {
            var notice = SystemEventDelivery.deliver(event, null, null);
            if (notice != null) assertTrue(notice.join(Duration.ofSeconds(15)), "the notice's thread ended");
        } finally {
            unsubscribe.run();
        }
        var after = GET("/api/system/back");

        assertEquals(1, published.size());
        assertEquals(200, after.status.intValue());
        assertEquals("{\"systemBack\":" + published.getFirst() + "}", getContent(after));
        assertEquals(event.id(), json(after).getAsJsonObject("systemBack").get("id").getAsString());
    }

    @Test
    void anAgentIsRefusedTheJClawIsBackNoticeMainIncluded() {
        var main = mainWithAConversation();

        var resp = asAgent(() -> GET(agentRequest(main.agentId(), main.conversationId()), "/api/system/back"));

        assertEquals(403, resp.status.intValue());
        assertEquals("operator_only", json(resp).get("code").getAsString());
    }

    @Test
    void restartProgressRefusesAnUnauthenticatedCaller() {
        assertEquals(401, GET("/api/system/restart/progress").status.intValue());
    }

    @Test
    void restartProgressReportsTheRestartThatBroughtThisJvmUpAndWhatItStillConnects() throws IOException {
        long started = Play.startedAt / 1000;
        writeRestartStatus("""
                {"startedAt":%d,"state":"done","reason":"","finishedAt":%d,"phases":[
                 {"id":"stop","label":"Stopping JClaw","start":%d,"end":%d},
                 {"id":"java","label":"Installing Java 25.0.5","start":%d,"end":%d},
                 {"id":"start","label":"Starting JClaw (connecting channels)","start":%d,"end":%d}]}
                """.formatted(started - 30, started + 2, started - 30, started - 25, started - 25, started - 18, started - 18, started + 2));
        login();
        var body = json(GET("/api/system/restart/progress"));

        assertEquals("jclaw", body.get("source").getAsString());
        assertEquals("done", body.get("state").getAsString());
        assertTrue(body.get("failure").isJsonNull());
        assertEquals(JsonParser.parseString("""
                [{"id":"stop","label":"Stopping JClaw","state":"done","seconds":5},
                 {"id":"java","label":"Installing Java 25.0.5","state":"done","seconds":7},
                 {"id":"start","label":"Starting JClaw (connecting channels)","state":"done","seconds":20}]"""), body.get("steps"));
        // Earlier classes in this JVM leave rows in the database, so its counts are theirs too; the shape is this route's.
        var services = body.getAsJsonObject("services");
        assertEquals(Set.of("channels", "mcpConnected", "mcpConfigured", "settled"), services.keySet());
        assertTrue(services.get("channels").isJsonArray());
        assertTrue(services.get("mcpConnected").getAsInt() >= 0 && services.get("mcpConfigured").getAsInt() >= 0);
        assertTrue(services.get("settled").getAsJsonPrimitive().isBoolean());
    }

    @Test
    void aRestartUnderWayIsReportedWithThePhaseItIsIn() throws IOException {
        long now = Instant.now().getEpochSecond();
        writeRestartStatus("""
                {"startedAt":%d,"state":"running","reason":"","finishedAt":0,"phases":[
                 {"id":"stop","label":"Stopping JClaw","start":%d,"end":0}]}""".formatted(now - 3, now - 3));
        login();
        var body = json(GET("/api/system/restart/progress"));

        assertEquals("running", body.get("state").getAsString());
        var phase = body.getAsJsonArray("steps").get(0).getAsJsonObject();
        assertEquals("Stopping JClaw", phase.get("label").getAsString());
        assertEquals("running", phase.get("state").getAsString());
        long seconds = phase.get("seconds").getAsLong();
        assertTrue(seconds >= 3 && seconds < 60, () -> "seconds=" + seconds);
    }

    @Test
    void aRestartThatEndedBeforeThisJvmStartedIsAnEarlierOne() throws IOException {
        long started = Play.startedAt / 1000;
        writeRestartStatus("""
                {"startedAt":%d,"state":"failed","reason":"JClaw did not start","finishedAt":%d,"phases":[
                 {"id":"stop","label":"Stopping JClaw","start":%d,"end":0}]}""".formatted(started - 600, started - 590, started - 600));
        login();
        var body = json(GET("/api/system/restart/progress"));

        assertEquals("none", body.get("state").getAsString());
        assertTrue(body.get("failure").isJsonNull());
        assertEquals(0, body.getAsJsonArray("steps").size());
    }

    @Test
    void aFailureAfterThisJvmStartedCarriesItsReason() throws IOException {
        long started = Play.startedAt / 1000;
        writeRestartStatus("""
                {"startedAt":%d,"state":"failed","reason":"JClaw did not answer within 120 seconds","finishedAt":%d,"phases":[
                 {"id":"start","label":"Starting JClaw (connecting channels)","start":%d,"end":0}]}""".formatted(started - 10, started + 1, started - 10));
        login();
        var body = json(GET("/api/system/restart/progress"));

        assertEquals("failed", body.get("state").getAsString());
        assertEquals("JClaw did not answer within 120 seconds", body.get("failure").getAsString());
        assertEquals(JsonParser.parseString("[{\"id\":\"start\",\"label\":\"Starting JClaw (connecting channels)\",\"state\":\"failed\",\"seconds\":11}]"),
                body.get("steps"));
    }

    @Test
    void noStatusFileOrATornOneReadsAsNoRestart() throws IOException {
        // A test JVM shares the checkout's logs/, where the live instance's jclaw.sh writes, with the others.
        assertEquals(Path.of("logs", "restart-test", TestJvm.number(), "restart-status.json"),
                Play.applicationPath.toPath().relativize(RestartService.statusFile()));
        login();
        assertEquals("none", json(GET("/api/system/restart/progress")).get("state").getAsString());
        writeRestartStatus("{\"startedAt\":1,\"state\":\"done\",\"phases\":[{\"id\":");
        assertEquals("none", json(GET("/api/system/restart/progress")).get("state").getAsString());
    }

    // --- Java runtime ---

    @Test
    void javaRuntimeEndpointsRequireAuth() {
        assertEquals(401, GET("/api/system/java-runtime").status.intValue());
        assertEquals(401, POST("/api/system/java-runtime", "application/json", "{}").status.intValue());
        assertEquals(401, DELETE("/api/system/java-runtime").status.intValue());
        assertEquals(0, stagings.size());
    }

    @Test
    void thisCheckoutsJavaIsExternalSoANewerPatchIsOnlyReported() {
        login();
        var current = System.getProperty("java.version");
        // This JVM and this checkout, but never a container: /.dockerenv in a dev container would make it one.
        JavaRuntimeService.setEnvironmentForTest(new JavaRuntimeService.Environment(Play.applicationPath.toPath(),
                Path.of(System.getProperty("java.home")), current, System.getProperty("java.vendor"),
                System.getProperty("os.name"), System.getProperty("os.arch"), false));
        JavaRuntimeService.setLatestForTest(release(current + ".1"));
        JavaRuntimeService.setStagerForTest((r, _, _) -> stagings.add(r));

        var body = json(GET("/api/system/java-runtime"));
        assertEquals("external", body.get("kind").getAsString());
        assertEquals(current, body.get("currentVersion").getAsString());
        assertEquals(current + ".1", body.get("latestVersion").getAsString());
        assertTrue(body.get("updateAvailable").getAsBoolean());
        assertEquals("[]", body.get("switches").toString());

        var refused = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(409, refused.status.intValue());
        assertEquals("JClaw runs on a Java it did not install (" + System.getProperty("java.home")
                + "), so that Java's vendor provides its updates.", json(refused).get("message").getAsString());
        assertEquals(0, stagings.size());
    }

    @Test
    void theBuiltInJavaDownloadsTheNewerPatchThenWaitsForTheNextRestart() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", false));
        JavaRuntimeService.setStagerForTest((r, data, _) -> {
            stagings.add(r);
            writeStaging(data, r.version());
        });

        var before = json(GET("/api/system/java-runtime"));
        assertEquals("built-in", before.get("kind").getAsString());
        assertEquals("25.0.4", before.get("currentVersion").getAsString());
        assertEquals("Azul Systems, Inc.", before.get("vendor").getAsString());
        assertEquals("Zulu", before.get("distribution").getAsString());
        assertEquals("25.0.5", before.get("latestVersion").getAsString());
        assertTrue(before.get("updateAvailable").getAsBoolean());
        assertTrue(before.get("stagedVersion").isJsonNull());
        assertTrue(before.get("rebuildsStartupCache").getAsBoolean());
        assertEquals("[{\"vendor\":\"Temurin\",\"version\":null,\"refusal\":\"Couldn't check Adoptium's catalog for a newer Java.\"}]",
                before.get("switches").toString());

        var accepted = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(202, accepted.status.intValue());
        assertEquals("{\"status\":\"ok\",\"version\":\"25.0.5\"}", getContent(accepted));
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        assertEquals(1, stagings.size());

        var ready = json(GET("/api/system/java-runtime"));
        assertEquals("25.0.5", ready.get("stagedVersion").getAsString());
        assertFalse(ready.get("downloading").getAsBoolean());
        assertTrue(ready.get("downloadError").isJsonNull());

        var again = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(409, again.status.intValue());
        assertEquals("Java 25.0.5 will be installed at the next restart.", json(again).get("message").getAsString());
        assertEquals(1, stagings.size());

        assertIsOk(DELETE("/api/system/java-runtime"));
        assertFalse(Files.exists(tmp.resolve("jclaw/data/jre.staged")));
        // The daily check never downloads again what the operator canceled.
        assertEquals(List.of("zulu-jre25.0.5.tar.gz"), JavaRuntimePatchCheck.handled(tmp.resolve("jclaw")));
        assertTrue(json(GET("/api/system/java-runtime")).get("stagedVersion").isJsonNull());
        assertEquals(404, DELETE("/api/system/java-runtime").status.intValue());
    }

    @Test
    void theDailyChecksLastFailureIsShownOnceUntilACheckSucceeds() throws Exception {
        login();
        var env = builtIn("25.0.4", false);
        JavaRuntimeService.setEnvironmentForTest(env);
        Tx.run(() -> AgentService.create("jf542-operator", "openrouter", "gpt-4.1"));
        var url = "https://cdn.azul.com/zulu/bin/zulu-jre25.0.5.tar.gz";
        JavaRuntimeService.Stager down = (_, _, _) -> {
            throw new IOException("HTTP 503 fetching " + url);
        };

        var before = json(GET("/api/system/java-runtime"));
        assertTrue(before.get("checkFailure").isJsonNull());
        assertTrue(before.get("checkFailureAt").isJsonNull());

        // The job's progress, which the panel's own downloads share.
        AppClock.runWith(Clock.fixed(Instant.parse("2026-11-20T09:00:00Z"), ZoneOffset.UTC),
                () -> JavaRuntimePatchCheck.run(env, () -> checked(release("25.0.5")), JavaRuntimeService.CURRENT,
                        down, "jf542-operator"));

        var failed = json(GET("/api/system/java-runtime"));
        assertEquals("Java 25.0.5 could not be downloaded: HTTP 503 fetching " + url + ".",
                failed.get("checkFailure").getAsString());
        assertEquals("2026-11-20T09:00:00Z", failed.get("checkFailureAt").getAsString());
        assertTrue(failed.get("downloadError").isJsonNull(), failed.get("downloadError").toString());

        JavaRuntimePatchCheck.run(env, () -> checked(release("25.0.4")), new JavaRuntimeService.Download(), down,
                "jf542-operator");

        var settled = json(GET("/api/system/java-runtime"));
        assertTrue(settled.get("checkFailure").isJsonNull());
        assertTrue(settled.get("checkFailureAt").isJsonNull());
    }

    @Test
    void theNewestPatchIsDescribedInPlainWordsWithItsReleaseNotes() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", false));
        var psu = release("25.0.5");
        JavaRuntimeService.setLatestForTest(new JavaRuntimeService.Release(psu.version(), psu.url(), psu.sha256(),
                psu.archive(), "PSU"));

        var described = json(GET("/api/system/java-runtime"));
        assertEquals("a security and bug-fix release", described.get("releaseType").getAsString());
        assertEquals("https://docs.azul.com/core/release-notes", described.get("releaseNotesUrl").getAsString());
        assertEquals("Azul's latest release notes", described.get("releaseNotesLabel").getAsString());

        JavaRuntimeService.setLatestForTest(psu);
        var untyped = json(GET("/api/system/java-runtime"));
        assertTrue(untyped.get("releaseType").isJsonNull());
        assertEquals("https://docs.azul.com/core/release-notes", untyped.get("releaseNotesUrl").getAsString());
    }

    @Test
    void aBundleOnAHostJavaOffersTheSwitchAndStagesTheManagedJava() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(hostJava("25.0.3"));
        JavaRuntimeService.setStagerForTest((r, data, _) -> {
            stagings.add(r);
            writeStaging(data, r.version());
        });

        var before = json(GET("/api/system/java-runtime"));
        assertEquals("external", before.get("kind").getAsString());
        assertEquals("25.0.3", before.get("currentVersion").getAsString());
        assertEquals("[{\"vendor\":\"Zulu\",\"version\":\"25.0.5\",\"refusal\":null},{\"vendor\":\"Temurin\","
                + "\"version\":null,\"refusal\":\"Couldn't check Adoptium's catalog for a newer Java.\"}]", before.get("switches").toString());

        var accepted = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(202, accepted.status.intValue());
        assertEquals("{\"status\":\"ok\",\"version\":\"25.0.5\"}", getContent(accepted));
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        assertEquals(List.of("25.0.5"), stagings.stream().map(JavaRuntimeService.Release::version).toList());
        assertEquals("25.0.5", json(GET("/api/system/java-runtime")).get("stagedVersion").getAsString());

        var again = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(409, again.status.intValue());
        assertEquals("Java 25.0.5 will be installed at the next restart.", json(again).get("message").getAsString());
        assertEquals(1, stagings.size());
    }

    @Test
    void aZuluRespinOfTheRunningJavaVersionIsOfferedAndStagedByItsBuild() throws Exception {
        login();
        Files.createDirectories(tmp.resolve("jclaw/conf"));
        JavaRuntimeService.setEnvironmentForTest(new JavaRuntimeService.Environment(tmp.resolve("jclaw"), jreHome(),
                "25.0.5", "Azul Systems, Inc.", "Zulu25.38+105-CA", "Mac OS X", "aarch64", false));
        var respin = new JavaRuntimeService.Release("25.0.5", "https://cdn.azul.com/zulu/bin/zulu-jre25.0.5.tar.gz",
                "c3".repeat(32), "zulu-jre25.0.5.tar.gz", null, "25.38.107");
        JavaRuntimeService.setLatestForTest(respin);
        JavaRuntimeService.setStagerForTest((r, data, _) -> {
            stagings.add(r);
            writeStaging(data, r.version());
            Files.writeString(data.resolve("jre.staged/manifest"), "build=" + r.build() + "\n", StandardOpenOption.APPEND);
        });

        var before = json(GET("/api/system/java-runtime"));
        assertEquals("25.0.5", before.get("currentVersion").getAsString());
        assertEquals("25.38.105", before.get("currentBuild").getAsString());
        assertEquals("25.0.5", before.get("latestVersion").getAsString());
        assertEquals("25.38.107", before.get("latestBuild").getAsString());
        assertTrue(before.get("updateAvailable").getAsBoolean());

        assertEquals(202, POST("/api/system/java-runtime", "application/json", "{}").status.intValue());
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        assertEquals(List.of(respin), stagings);
        var ready = json(GET("/api/system/java-runtime"));
        assertEquals("25.0.5", ready.get("stagedVersion").getAsString());
        assertEquals("25.38.107", ready.get("stagedBuild").getAsString());

        assertIsOk(DELETE("/api/system/java-runtime"));
        JavaRuntimeService.setLatestForTest(new JavaRuntimeService.Release("25.0.5", respin.url(), respin.sha256(),
                respin.archive(), null, "25.38.105"));
        assertFalse(json(GET("/api/system/java-runtime")).get("updateAvailable").getAsBoolean());
        var same = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(409, same.status.intValue());
        assertEquals("Java 25.0.5 is up to date.", json(same).get("message").getAsString());
        assertEquals(1, stagings.size());
    }

    @Test
    void aSwitchThatWouldGoBackToAnOlderPatchIsNeitherOfferedNorStaged() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(hostJava("25.0.6"));
        JavaRuntimeService.setStagerForTest((r, _, _) -> stagings.add(r));

        var offered = json(GET("/api/system/java-runtime"));
        assertEquals("external", offered.get("kind").getAsString());
        var refusal = "Zulu 25.0.5 is older than the Java 25.0.6 JClaw runs on, so switching to it would undo fixes.";
        assertEquals("{\"vendor\":\"Zulu\",\"version\":\"25.0.5\",\"refusal\":\"" + refusal + "\"}",
                offered.get("switches").getAsJsonArray().get(0).toString());
        var refused = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(409, refused.status.intValue());
        assertEquals(refusal, json(refused).get("message").getAsString());
        assertEquals(0, stagings.size());
    }

    @Test
    void aSwitchToAVendorWhoseJavaDidNotStartOnThisSystemIsRefusedNamingTheSystemAndTheOtherIsStaged()
            throws Exception {
        login();
        Files.createDirectories(tmp.resolve("jclaw/data"));
        Files.writeString(tmp.resolve("jclaw/data/java-runtime.unrunnable"), "Zulu\n");
        JavaRuntimeService.setEnvironmentForTest(new JavaRuntimeService.Environment(tmp.resolve("jclaw"),
                Files.createDirectories(tmp.resolve("nix/store/openjdk-headless-25")), "25.0.3", "N/A", "Linux",
                "aarch64", false));
        JavaRuntimeService.setCatalogForTest(v -> new JavaRuntimeService.Answer(
                v == JavaRuntimeService.Vendor.TEMURIN ? temurin("25.0.5.1") : release("25.0.5.1"), null));
        JavaRuntimeService.setStagerForTest((r, _, _) -> stagings.add(r));
        var zulu = "Zulu cannot run on this system (Linux aarch64): it did not start when JClaw tried it here.";

        var offered = json(GET("/api/system/java-runtime"));
        assertEquals("[{\"vendor\":\"Zulu\",\"version\":null,\"refusal\":\"" + zulu + "\"},"
                + "{\"vendor\":\"Temurin\",\"version\":\"25.0.5.1\",\"refusal\":null}]", offered.get("switches").toString());
        for (var body : List.of("{}", "{\"vendor\": \"Zulu\"}")) {
            var refused = POST("/api/system/java-runtime", "application/json", body);
            assertEquals(409, refused.status.intValue(), body);
            assertEquals(zulu, json(refused).get("message").getAsString(), body);
        }
        assertEquals(0, stagings.size());

        assertEquals(202, POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Temurin\"}").status.intValue());
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        assertEquals(List.of(temurin("25.0.5.1")), stagings);
    }

    @Test
    void onTemurinThePanelAsksAdoptiumAndOffersItsPatchWithItsOwnNotesAndTheSwitchBackToZulu() throws Exception {
        login();
        Files.createDirectories(tmp.resolve("jclaw/conf"));
        JavaRuntimeService.setEnvironmentForTest(new JavaRuntimeService.Environment(tmp.resolve("jclaw"), jreHome(),
                "25.0.5", "Eclipse Adoptium", "Temurin-25.0.5+8", "Mac OS X", "aarch64", false));
        var patch = temurin("25.0.5.1");
        JavaRuntimeService.setCatalogForTest(v -> new JavaRuntimeService.Answer(
                v == JavaRuntimeService.Vendor.TEMURIN ? patch : release("25.0.6"), null));
        JavaRuntimeService.setStagerForTest((r, _, _) -> stagings.add(r));

        var before = json(GET("/api/system/java-runtime"));
        assertEquals("built-in", before.get("kind").getAsString());
        assertEquals("Temurin", before.get("distribution").getAsString());
        assertEquals("25.0.5.1", before.get("latestVersion").getAsString());
        assertTrue(before.get("latestBuild").isJsonNull());
        assertTrue(before.get("updateAvailable").getAsBoolean());
        assertEquals("https://adoptium.net/temurin/release-notes/?version=jdk-25.0.5.1%2B2",
                before.get("releaseNotesUrl").getAsString());
        assertEquals("Release notes for Temurin 25.0.5.1", before.get("releaseNotesLabel").getAsString());
        assertEquals("[{\"vendor\":\"Zulu\",\"version\":\"25.0.6\",\"refusal\":null}]", before.get("switches").toString());

        assertEquals(202, POST("/api/system/java-runtime", "application/json", "{}").status.intValue());
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        assertEquals(202, POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"temurin\"}").status.intValue());
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        var back = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Zulu\"}");
        assertEquals("{\"status\":\"ok\",\"version\":\"25.0.6\"}", getContent(back));
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        assertEquals(List.of(patch, patch, release("25.0.6")), stagings);
    }

    @Test
    void aBuiltInZuluSwitchesToTemurinAtTheSameVersionAndWaitsForTheNextRestart() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.5.1", false));
        var same = temurin("25.0.5.1");
        JavaRuntimeService.setCatalogForTest(v -> new JavaRuntimeService.Answer(
                v == JavaRuntimeService.Vendor.TEMURIN ? same : release("25.0.5.1"), null));
        JavaRuntimeService.setStagerForTest((r, data, _) -> {
            stagings.add(r);
            writeStaging(data, r.version());
            Files.writeString(data.resolve("jre.staged/manifest"), "vendor=" + r.vendor().label + "\n",
                    StandardOpenOption.APPEND);
        });

        var before = json(GET("/api/system/java-runtime"));
        assertFalse(before.get("updateAvailable").getAsBoolean());
        assertEquals("[{\"vendor\":\"Temurin\",\"version\":\"25.0.5.1\",\"refusal\":null}]", before.get("switches").toString());
        var sameVendor = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Zulu\"}");
        assertEquals("Java 25.0.5.1 is up to date.", json(sameVendor).get("message").getAsString());

        var accepted = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Temurin\"}");
        assertEquals(202, accepted.status.intValue());
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        assertEquals(List.of(same), stagings);
        var ready = json(GET("/api/system/java-runtime"));
        assertEquals("25.0.5.1", ready.get("stagedVersion").getAsString());
        assertEquals("Temurin", ready.get("stagedVendor").getAsString());

        var waiting = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Temurin\"}");
        assertEquals(409, waiting.status.intValue());
        assertEquals("Java 25.0.5.1 will be installed at the next restart.", json(waiting).get("message").getAsString());
        assertEquals(1, stagings.size());
    }

    @Test
    void aSwitchToAnOlderJavaOrToAVendorWithNoJreHereIsNeitherOfferedNorStaged() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.5.1", false));
        JavaRuntimeService.setStagerForTest((r, _, _) -> stagings.add(r));

        JavaRuntimeService.setCatalogForTest(v -> new JavaRuntimeService.Answer(
                v == JavaRuntimeService.Vendor.TEMURIN ? temurin("25.0.5") : release("25.0.5.1"), null));
        var older = "Temurin 25.0.5 is older than the Zulu 25.0.5.1 JClaw runs on, so switching to it would undo fixes.";
        assertEquals("[{\"vendor\":\"Temurin\",\"version\":\"25.0.5\",\"refusal\":\"" + older + "\"}]",
                json(GET("/api/system/java-runtime")).get("switches").toString());
        var refused = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Temurin\"}");
        assertEquals(409, refused.status.intValue());
        assertEquals(older, json(refused).get("message").getAsString());

        var none = "Adoptium's catalog lists no Java 25 runtime for mac/aarch64.";
        JavaRuntimeService.setCatalogForTest(v -> v == JavaRuntimeService.Vendor.TEMURIN
                ? new JavaRuntimeService.Answer(null, none) : new JavaRuntimeService.Answer(release("25.0.5.1"), null));
        assertEquals("[{\"vendor\":\"Temurin\",\"version\":null,\"refusal\":\"" + none + "\"}]",
                json(GET("/api/system/java-runtime")).get("switches").toString());
        var noJre = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Temurin\"}");
        assertEquals(409, noJre.status.intValue());
        assertEquals(none, json(noJre).get("message").getAsString());

        var unknown = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Corretto\"}");
        assertEquals(400, unknown.status.intValue());
        assertEquals("Field 'vendor' must be \"Zulu\" or \"Temurin\".", json(unknown).get("message").getAsString());
        assertEquals(0, stagings.size());
    }

    @Test
    void aWslInstallOnAWindowsDriveOffersNoSwitch() throws Exception {
        login();
        var host = hostJava("25.0.3");
        JavaRuntimeService.setEnvironmentForTest(new JavaRuntimeService.Environment(host.app(), host.javaHome(), "25.0.3",
                "Ubuntu", "Linux", "amd64", false, true));
        JavaRuntimeService.setStagerForTest((r, _, _) -> stagings.add(r));

        var offered = json(GET("/api/system/java-runtime"));
        assertEquals("external", offered.get("kind").getAsString());
        assertEquals("[]", offered.get("switches").toString());
        var refused = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Temurin\"}");
        assertEquals(409, refused.status.intValue());
        assertEquals("JClaw runs in WSL from a Windows folder, where a start from Git Bash would also pick up a Java at "
                + tmp.resolve("jclaw/jre") + ", so it stays on the distro's Java; install JClaw with install.sh inside the "
                + "distro for a Java it keeps patched.", json(refused).get("message").getAsString());
        assertEquals(0, stagings.size());
    }

    @Test
    void aDownloadInFlightCannotBeCancelledOrStartedTwice() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", false));
        var release = new CountDownLatch(1);
        JavaRuntimeService.setStagerForTest((r, _, p) -> {
            stagings.add(r);
            p.percent(40);
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertEquals(202, POST("/api/system/java-runtime", "application/json", "{}").status.intValue());
            waitUntil(() -> Integer.valueOf(40).equals(JavaRuntimeService.CURRENT.currentPercent()));
            var running = json(GET("/api/system/java-runtime"));
            assertTrue(running.get("downloading").getAsBoolean());
            assertEquals(40, running.get("downloadPercent").getAsInt());

            var cancel = DELETE("/api/system/java-runtime");
            assertEquals(409, cancel.status.intValue());
            assertEquals("A newer Java is still downloading; cancel it once the download has finished.",
                    json(cancel).get("message").getAsString());
            var twice = POST("/api/system/java-runtime", "application/json", "{}");
            assertEquals(409, twice.status.intValue());
            assertEquals("A newer Java is already downloading.", json(twice).get("message").getAsString());
            var aSwitch = POST("/api/system/java-runtime", "application/json", "{\"vendor\": \"Temurin\"}");
            assertEquals(409, aSwitch.status.intValue());
            assertEquals("A newer Java is already downloading.", json(aSwitch).get("message").getAsString());
            assertEquals("25.0.5", running.get("downloadingVersion").getAsString());
            assertEquals("Zulu", running.get("downloadingVendor").getAsString());
        } finally {
            release.countDown();
            waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        }
        assertEquals(1, stagings.size());
        var ended = json(GET("/api/system/java-runtime"));
        assertFalse(ended.get("downloading").getAsBoolean());
        assertTrue(ended.get("downloadPercent").isJsonNull());
    }

    @Test
    void whileAJavaDownloadsOrWaitsForTheRestartTheGetOffersNoSwitchAndAsksOnlyItsOwnCatalog() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", false));
        var asked = new CopyOnWriteArrayList<JavaRuntimeService.Vendor>();
        JavaRuntimeService.setCatalogForTest(v -> {
            asked.add(v);
            return new JavaRuntimeService.Answer(v == JavaRuntimeService.Vendor.TEMURIN ? temurin("25.0.5")
                    : release("25.0.5"), null);
        });
        var release = new CountDownLatch(1);
        JavaRuntimeService.setStagerForTest((r, data, p) -> {
            stagings.add(r);
            p.percent(40);
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            writeStaging(data, r.version());
        });

        assertEquals("[{\"vendor\":\"Temurin\",\"version\":\"25.0.5\",\"refusal\":null}]",
                json(GET("/api/system/java-runtime")).get("switches").toString());
        try {
            assertEquals(202, POST("/api/system/java-runtime", "application/json", "{}").status.intValue());
            waitUntil(() -> Integer.valueOf(40).equals(JavaRuntimeService.CURRENT.currentPercent()));
            asked.clear();
            var running = json(GET("/api/system/java-runtime"));
            assertTrue(running.get("downloading").getAsBoolean());
            assertEquals("[]", running.get("switches").toString());
            assertEquals(List.of(JavaRuntimeService.Vendor.ZULU), asked);
        } finally {
            release.countDown();
            waitUntil(() -> !JavaRuntimeService.CURRENT.active());
        }

        asked.clear();
        var ready = json(GET("/api/system/java-runtime"));
        assertEquals("25.0.5", ready.get("stagedVersion").getAsString());
        assertEquals("[]", ready.get("switches").toString());
        assertEquals(List.of(JavaRuntimeService.Vendor.ZULU), asked);
    }

    @Test
    void aContainerOrAnUpToDateJavaIsOfferedNoDownload() throws IOException {
        login();
        JavaRuntimeService.setStagerForTest((r, _, _) -> stagings.add(r));

        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", true));
        assertEquals("container", json(GET("/api/system/java-runtime")).get("kind").getAsString());
        var container = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(409, container.status.intValue());
        assertEquals("The runtime comes with the Docker image; pull a newer image to update Java.",
                json(container).get("message").getAsString());

        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.5", false));
        assertFalse(json(GET("/api/system/java-runtime")).get("updateAvailable").getAsBoolean());
        var current = POST("/api/system/java-runtime", "application/json", "{}");
        assertEquals(409, current.status.intValue());
        assertEquals("Java 25.0.5 is up to date.", json(current).get("message").getAsString());
        assertEquals(0, stagings.size());
    }

    @Test
    void theJavaRuntimeReportsWhatTheLastStartDidAndOmitsTheCacheNoteOnWindows() throws Exception {
        login();
        var windows = new JavaRuntimeService.Environment(tmp.resolve("jclaw"), jreHome(), "25.0.4",
                "Azul Systems, Inc.", "Windows 11", "amd64", false);
        JavaRuntimeService.setEnvironmentForTest(windows);
        Files.createDirectories(tmp.resolve("jclaw/data"));
        Files.writeString(tmp.resolve("jclaw/data/java-runtime.status"), "kept Java 25.0.4: Java 25.0.5 failed its SHA-256 check\n");

        var body = json(GET("/api/system/java-runtime"));
        assertEquals("kept Java 25.0.4: Java 25.0.5 failed its SHA-256 check", body.get("lastStart").getAsString());
        assertFalse(body.get("lastStartAt").isJsonNull());
        assertFalse(body.get("rebuildsStartupCache").getAsBoolean());
    }

    @Test
    void theStartupCacheNoteGoesWhenTheCacheIsSwitchedOff() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", false));
        assertTrue(json(GET("/api/system/java-runtime")).get("rebuildsStartupCache").getAsBoolean());

        assertIsOk(POST("/api/system/aot-cache", "application/json", "{\"enabled\": false}"));

        assertFalse(json(GET("/api/system/java-runtime")).get("rebuildsStartupCache").getAsBoolean());
    }

    @Test
    void inTestModeNothingIsDownloadedWithoutAStager() throws Exception {
        login();
        JavaRuntimeService.setEnvironmentForTest(builtIn("25.0.4", false));

        assertEquals(202, POST("/api/system/java-runtime", "application/json", "{}").status.intValue());
        waitUntil(() -> !JavaRuntimeService.CURRENT.active());

        assertEquals("Java 25.0.5 could not be downloaded: in test mode a Java runtime downloads only through setStagerForTest",
                json(GET("/api/system/java-runtime")).get("downloadError").getAsString());
        assertFalse(Files.exists(tmp.resolve("jclaw/data/jre.staged")));
    }

    private static JavaRuntimeService.Release release(String version) {
        return new JavaRuntimeService.Release(version, "https://cdn.azul.com/zulu/bin/zulu-jre" + version + ".tar.gz",
                "c3".repeat(32), "zulu-jre" + version + ".tar.gz");
    }

    private static JavaRuntimeService.Checked checked(JavaRuntimeService.Release release) {
        return new JavaRuntimeService.Checked(new JavaRuntimeService.Answer(release, null), null);
    }

    private static JavaRuntimeService.Release temurin(String version) {
        var name = "OpenJDK25U-jre_aarch64_mac_hotspot_" + version + "_2.tar.gz";
        return new JavaRuntimeService.Release(version, "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-"
                + version + "%2B2/" + name, "d4".repeat(32), name, null, null, JavaRuntimeService.Vendor.TEMURIN,
                "https://adoptium.net/temurin/release-notes/?version=jdk-" + version + "%2B2");
    }

    /** {@code <tmp>/jclaw} running on the Java in its {@code jre/}: the installer's layout. */
    private JavaRuntimeService.Environment builtIn(String version, boolean container) throws IOException {
        Files.createDirectories(tmp.resolve("jclaw/conf"));
        return new JavaRuntimeService.Environment(tmp.resolve("jclaw"), jreHome(), version, "Azul Systems, Inc.",
                "Mac OS X", "aarch64", container);
    }

    /** {@code <tmp>/jclaw} running on a Java outside its {@code jre/}: an install on the host's Java. */
    private JavaRuntimeService.Environment hostJava(String version) throws IOException {
        Files.createDirectories(tmp.resolve("jclaw/conf"));
        return new JavaRuntimeService.Environment(tmp.resolve("jclaw"),
                Files.createDirectories(tmp.resolve("host/zulu-25.jdk/Contents/Home")), version, "Azul Systems, Inc.",
                "Mac OS X", "aarch64", false);
    }

    private Path jreHome() throws IOException {
        return Files.createDirectories(tmp.resolve("jclaw/jre/zulu25/Contents/Home"));
    }

    private static void writeStaging(Path data, String version) throws IOException {
        var dir = Files.createDirectories(data.resolve("jre.staged"));
        Files.writeString(dir.resolve("zulu-jre" + version + ".tar.gz"), "bytes");
        Files.writeString(dir.resolve("manifest"), "version=" + version + "\nsha256=" + "c3".repeat(32)
                + "\narchive=zulu-jre" + version + ".tar.gz\n");
    }

    private static Object constant(String type, String field) throws ReflectiveOperationException {
        var f = Class.forName(type, true, Play.classloader).getDeclaredField(field);
        f.setAccessible(true);
        return f.get(null);
    }

    private static void writeRestartStatus(String json) throws IOException {
        Files.createDirectories(RestartService.statusFile().getParent());
        Files.writeString(RestartService.statusFile(), json);
    }

    private static final Instant TOOK_AT = Instant.parse("2026-12-30T10:15:00Z");

    /** The refusal that names {@code chats}, which Settings shows the operator word for word. */
    private static String refusalNaming(String chats) {
        return "JClaw was not restarted. Still writing a reply, which a restart would cut off: " + chats
                + ". Wait until that is done, or confirm restarting over it.";
    }

    /** Every chat {@link #chat} made, whose queue teardown forgets. */
    private final List<Long> chats = new ArrayList<>();

    /** A web chat of main's titled {@code preview}, whose queue no earlier class left behind. */
    private long chat(String preview) {
        long id = Tx.run(() -> {
            var found = Agent.findByName(Agent.MAIN_AGENT_NAME);
            var main = found != null ? found : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1");
            var c = ConversationService.create(main, "web", "admin-" + UUID.randomUUID());
            c.preview = preview;
            c.save();
            return c.id;
        });
        ConversationQueue.forgetForTest(id);
        chats.add(id);
        return id;
    }

    /** Makes {@code conversationId} busy with a turn that took it at {@code at}; returns the generation to release. */
    private static long takeAt(long conversationId, Instant at) {
        Agent agent = Tx.run(() -> Conversation.<Conversation>findById(conversationId).agent);
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC), () -> ConversationQueue.tryAcquireOwnership(
                conversationId, new QueuedMessage("hi", "web", "admin", agent), null));
    }

    private static String confirming(Long... ids) {
        return GSON.toJson(Map.of("confirmedConversationIds", List.of(ids)));
    }

    private static List<Long> liveIds(JsonObject body) {
        var ids = new ArrayList<Long>();
        for (var row : body.getAsJsonArray("runningConversations")) ids.add(row.getAsJsonObject().get("id").getAsLong());
        return ids;
    }

    private static JsonObject json(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static void waitUntil(BooleanSupplier condition) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(condition::getAsBoolean);
    }

    /**
     * The 202's note for the plan's mode: this test JVM's own mode decides which one a run reaches.
     *
     * @param afterTurn true for main's restart, which waits for its turn to end
     */
    private static String expectedNote(String mode, boolean afterTurn) {
        var stop = afterTurn
                ? "JClaw stops when the turn that asked for the restart ends, or 60 s from now if it is still running, "
                  + "so that turn's closing reply is saved. Another chat that starts a reply before then has until "
                  + "those 60 s are over to finish it, or JClaw is not restarted and the conversation that asked gets a "
                  + "notice saying so"
                : "JClaw stops within a few seconds, and the turn that asked for the restart ends with it";
        var back = stop + ". Once JClaw is back, the conversation that asked gets a notice that begins \"JClaw is back "
                + "after the restart you asked for.\" and says when JClaw went down and came back";
        var dev = "DEV".equals(mode);
        if (!afterTurn) {
            return dev
                    ? back + ". A dev-mode restart records no progress."
                    : back + " and how the restart went, which GET /api/system/restart/progress also reports.";
        }
        var noCheck = ". No turn of yours runs then, so never say you will check on the restart or report back: "
                + "say the user can ask you how it went";
        return dev
                ? back + noCheck + ". A dev-mode restart records no progress."
                : back + " and how the restart went" + noCheck + ", which GET /api/system/restart/progress then reports.";
    }

    /** What the next boot reads about each recorded hand-off. */
    private static List<String> described(List<SystemEvents.SystemEvent> events) {
        return events.stream().map(e -> "%s by %s in %s".formatted(e.kind().subcommand(), e.requester(),
                e.conversationId() == null ? "no conversation" : "conversation " + e.conversationId())).toList();
    }

    private record MainAndConversation(Long agentId, Long conversationId) {}

    /** setup() wipes the database, provisioned main included, so main is created here as AgentSystemTest does. */
    private static MainAndConversation mainWithAConversation() {
        return Tx.run(() -> {
            var found = Agent.findByName(Agent.MAIN_AGENT_NAME);
            var main = found != null ? found : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1");
            return new MainAndConversation(main.id, ConversationService.create(main, "web", "admin").id);
        });
    }

    /** A jclaw_api call as it arrives: the bearer, the calling agent, and the conversation its turn runs in. */
    private static Http.Request agentRequest(Long agentId, @Nullable Long conversationId) {
        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
        if (conversationId != null) {
            request.headers.put(RequestPrincipal.CALLER_CONVERSATION_HEADER,
                    new Http.Header(RequestPrincipal.CALLER_CONVERSATION_HEADER, String.valueOf(conversationId)));
        }
        return request;
    }

    /** A bearer call answers with a Set-Cookie carrying the agent principal; FunctionalTest's cookie jar is JVM-global. */
    private Http.Response asAgent(Supplier<Http.Response> call) {
        try {
            return call.get();
        } finally {
            clearCookies();
        }
    }
}
