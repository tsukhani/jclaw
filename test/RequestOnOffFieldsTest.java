import channels.ChannelTransport;
import channels.SlackWebApi;
import channels.TelegramChannel;
import channels.TelegramPollingRunnerTestHooks;
import channels.WhatsAppCloudApiProbe;
import channels.WhatsAppCobaltRunner;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.ProviderRegistry;
import models.Agent;
import models.AgentBoundBinding;
import models.ChannelConfig;
import models.Conversation;
import models.ScrapeJob;
import models.SlackBinding;
import models.Task;
import models.TelegramBinding;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import play.Play;
import play.db.DB;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ProviderModelLists;
import services.SkillPromotionService;
import services.TailscaleFunnel;
import services.Tx;
import services.WireGuardAccess;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * An on/off field sent as anything but true, false or null is a 400 that names it, on every route that takes one, and
 * nothing the request carried is stored. Gson reads {@code 1} and {@code "yes"} as false, so such a request used to
 * switch the thing off and answer 200.
 */
class RequestOnOffFieldsTest extends FunctionalTest {

    private static final List<String> NOT_BOOLEANS = List.of("1", "\"yes\"", "{}");
    /** Every table a request below could write. */
    private static final List<String> TABLES = List.of("agent", "slack_binding", "telegram_binding", "whatsapp_binding",
            "channel_config", "agent_tool_config", "agent_skill_config", "conversation", "config", "task", "scrape_job");
    private static final String PROVIDER = "onoff-provider";
    private static final String NEW_PROVIDER = "onoff-new-provider";
    private static final String NEW_AGENT = "onoff-new-agent";
    private static final String CHANNEL = "onoff-channel";
    private static final String BOUND_TOKEN = "onoff-bound-token";
    private static final String NEW_TOKEN = "onoff-new-token";
    private static final List<String> MEDIA_SWITCHES = List.of("visionEnabled", "captionsEnabled", "audioEnabled",
            "transcriptionEnabled", "videoEnabled", "videoInterpretationEnabled");
    private static final List<String> AGENT_SWITCHES = Stream.concat(Stream.of("enabled", "acpAllowed", "serviceAgent",
            "compressionEnabled", "compressionJson", "compressionCode", "compressionText", "memoryAutocaptureEnabled"),
            MEDIA_SWITCHES.stream()).toList();
    private static final List<String> MODEL_FLAGS = List.of("supportsThinking", "alwaysThinks", "supportsVision",
            "supportsAudio", "supportsVideo", "supportsTools");

    private final Map<String, String> ids = new HashMap<>();
    private MockTelegramServer telegram;
    private Object liveAuthTester;
    private Object liveScopeProber;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        AuthFixture.seedAdminPassword("changeme");
        SlackWebApi.AuthTester noIdentity = _ ->
                new SlackWebApi.AuthTestResult(false, null, null, null, null, "invalid_auth");
        SlackWebApi.ScopeProber noScopes = _ -> "invalid_auth";
        liveAuthTester = swapSlack("authTester", noIdentity);
        liveScopeProber = swapSlack("scopeProber", noScopes);
        WhatsAppCloudApiProbe.installForTest((_, _) -> new WhatsAppCloudApiProbe.Verified("Test Biz", "+1 555-0000"));
        TailscaleFunnel.setRunnerForTest((_, _) -> new TailscaleFunnel.ExecResult(1, "", "not installed", false));
        telegram = new MockTelegramServer();
        telegram.start();
        TelegramChannel.installForTest(BOUND_TOKEN, telegram.telegramUrl());
        TelegramChannel.installForTest(NEW_TOKEN, telegram.telegramUrl());
        seed();
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void putBack() throws Exception {
        swapSlack("authTester", liveAuthTester);
        swapSlack("scopeProber", liveScopeProber);
        WhatsAppCloudApiProbe.clearForTest();
        WhatsAppCobaltRunner.stop();
        TelegramPollingRunnerTestHooks.clear();
        TelegramChannel.clearForTest(BOUND_TOKEN);
        TelegramChannel.clearForTest(NEW_TOKEN);
        telegram.close();
        for (var prefix : List.of("provider." + PROVIDER + ".", "provider." + NEW_PROVIDER + ".")) {
            for (var row : ConfigService.entriesUnder(prefix)) ConfigService.delete(row.key());
        }
        for (var key : List.of(WireGuardAccess.CFG_ENABLED, WireGuardAccess.CFG_PUBLIC_BASE_URL,
                TailscaleFunnel.CFG_ENABLED, TailscaleFunnel.CFG_PORT)) {
            ConfigService.delete(key);
        }
        ProviderRegistry.refreshNow();
        TailscaleFunnel.resetForTest();
        WireGuardAccess.resetForTest();
        WireGuardAccess.syncMarker(WireGuardAccess.markerFile(), false);
        var workspace = AgentService.workspacePath(NEW_AGENT);
        if (Files.exists(workspace)) SkillPromotionService.deleteRecursive(workspace);
        clearCookies();
    }

    // ===== Anything but true, false or null =====

    static Stream<Arguments> fields() {
        var out = new ArrayList<Arguments>();
        out.add(field("POST /api/channels/slack/bindings", "enabled",
                "{\"botToken\":\"xoxb-new\",\"signingSecret\":\"s\",\"agentId\":#free,@}"));
        out.add(field("PUT /api/channels/slack/bindings/#slack", "enabled", "{\"replyToMode\":\"all\",@}"));
        out.add(field("POST /api/channels/telegram/bindings", "enabled", "{\"botToken\":\"" + NEW_TOKEN
                + "\",\"telegramUserId\":\"42\",\"transport\":\"WEBHOOK\",\"agentId\":#free,@}"));
        out.add(field("PUT /api/channels/telegram/bindings/#telegram", "enabled",
                "{\"webhookBaseUrl\":\"https://changed.example.com\",@}"));
        out.add(field("POST /api/channels/whatsapp/bindings", "enabled",
                "{\"phoneNumberId\":\"222\",\"accessToken\":\"t\",\"agentId\":#free,@}"));
        out.add(field("PUT /api/channels/whatsapp/bindings/#whatsapp", "enabled", "{\"templateName\":\"changed\",@}"));
        out.add(field("PUT /api/channels/" + CHANNEL, "enabled", "{\"config\":{\"note\":\"changed\"},@}"));
        out.add(field("PUT /api/agents/#bound/skills/onoff-skill", "enabled", "{@}"));
        out.add(field("PUT /api/agents/#bound/tools/onoff_tool", "enabled", "{@}"));
        out.add(field("PUT /api/agents/#bound/tool-groups/onoff-server", "enabled", "{@}"));
        out.add(field("POST /api/tailscale", "enabled", "{\"port\":8443,@}"));
        out.add(field("POST /api/wireguard", "enabled", "{\"publicBaseUrl\":\"https://changed.example.com\",@}"));
        out.add(field("POST /api/system/aot-cache", "enabled", "{@}"));
        out.add(field("POST /api/conversations/#conversation/queue/always-interrupt", "on", "{@}"));
        out.add(field("POST /api/evals/capture", "local", "{\"suite\":\"no-such-suite\",\"agent\":\"onoff-bound\",@}"));
        out.add(field("POST /api/memories/evals/generate", "dryRun", "{\"agentId\":\"#free\",@}"));
        // The unknown path stops a request that gets past the field before it starts a run.
        out.add(field("POST /api/metrics/loadtest", "compress", "{\"path\":\"nowhere\",@}"));
        out.add(field("POST /api/metrics/loadtest", "toolAgent", "{\"path\":\"nowhere\",@}"));
        for (var key : List.of("paused", "autoDeleteOnComplete")) {
            out.add(field("POST /api/tasks", key,
                    "{\"agentId\":#bound,\"name\":\"onoff-new-task\",\"schedule\":\"2h\",@}"));
            out.add(field("PATCH /api/tasks/#task", key, "{\"description\":\"changed\",@}"));
        }
        // The empty proxy likewise stops a scrape before it is queued.
        out.addAll(Stream.of("sameHostOnly", "respectRobots", "seedFromSitemap", "metadata")
                .map(key -> field("POST /api/scrape-jobs", key,
                        "{\"agentId\":#bound,\"url\":\"https://site.example.test/\",\"proxy\":{},@}")).toList());
        out.addAll(Stream.of("sameHostOnly", "respectRobots", "seedFromSitemap", "metadata")
                .map(key -> field("POST /api/scrape-jobs/#scrape/run", key,
                        "{\"url\":\"https://site.example.test/\",\"proxy\":{},@}")).toList());
        out.add(field("POST /api/agents", "serviceAgent", newAgent()));
        return Stream.of(out.stream(),
                MEDIA_SWITCHES.stream().map(key -> field("POST /api/agents", key, newAgent())),
                AGENT_SWITCHES.stream().map(key -> field("PUT /api/agents/#bound", key,
                        "{\"description\":\"changed\",\"compressionTargetRatio\":0.9,@}")),
                MODEL_FLAGS.stream().map(key -> field("POST /api/providers", key, "{\"name\":\"" + NEW_PROVIDER
                        + "\",\"baseUrl\":\"https://llm.example.test/v1\",\"models\":[{\"id\":\"m1\",@}]}")),
                MODEL_FLAGS.stream().map(key -> field("POST /api/providers/" + PROVIDER + "/models", key,
                        "{\"id\":\"m2\",@}")),
                MODEL_FLAGS.stream().map(key -> field("PUT /api/providers/" + PROVIDER + "/models/m1", key,
                        "{\"name\":\"changed\",@}"))).flatMap(Function.identity());
    }

    private static String newAgent() {
        return "{\"name\":\"" + NEW_AGENT + "\",\"modelProvider\":\"" + PROVIDER + "\",\"modelId\":\"m1\",@}";
    }

    /** {@code body} has {@code @} where the field goes, and {@code #name} for the id seeded under that name. */
    private static Arguments field(String route, String key, String body) {
        return Arguments.of(route, key, body);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("fields")
    void anythingButABooleanIsRefusedByNameAndNothingIsStored(String route, String key, String body) throws Exception {
        var before = stored();

        var answers = NOT_BOOLEANS.stream()
                .map(value -> value + " -> " + answer(send(route, body.replace("@", "\"" + key + "\":" + value)))).toList();

        var refused = " -> 400 invalid_request " + key + " must be true or false";
        assertEquals(NOT_BOOLEANS.stream().map(value -> value + refused).toList(), answers);
        assertEquals(before, stored());
        assertFalse(Files.exists(AgentService.workspacePath(NEW_AGENT)), "a refused create leaves no workspace");
    }

    @Test
    void aRefusedChannelSaveLeavesTheCachedChannelAsItWas() {
        send("PUT /api/channels/" + CHANNEL, "{\"config\":{\"note\":\"changed\"},\"enabled\":1}");

        assertEquals("{\"note\":\"seeded\"}", ChannelConfig.findByType(CHANNEL).configJson);
    }

    // ===== Absent and null =====

    @ParameterizedTest
    @CsvSource({
            "PUT /api/agents/#bound/skills/onoff-skill,                          enabled",
            "PUT /api/agents/#bound/tools/onoff_tool,                            enabled",
            "PUT /api/agents/#bound/tool-groups/onoff-server,                    enabled",
            "POST /api/tailscale,                                                enabled",
            "POST /api/wireguard,                                                enabled",
            "POST /api/system/aot-cache,                                         enabled",
            "POST /api/conversations/#conversation/queue/always-interrupt,       on",
    })
    void aRouteThatNeedsItsFieldRefusesAnAbsentOrNullOne(String route, String key) throws Exception {
        var before = stored();

        assertEquals(400, send(route, "{}").status.intValue());
        assertEquals(400, send(route, "{\"" + key + "\":null}").status.intValue());

        assertEquals(before, stored());
    }

    @Test
    void anAbsentOrNullFieldLeavesABindingAndAChannelAsTheyWere() {
        for (var body : List.of("{}", "{\"enabled\":null}")) {
            for (var path : List.of("slack/bindings/#slack", "telegram/bindings/#telegram", "whatsapp/bindings/#whatsapp",
                    CHANNEL)) {
                assertIsOk(send("PUT /api/channels/" + path, body));
            }
        }

        assertEquals("slack=true telegram=true whatsapp=true channel=true", Tx.run(() ->
                "slack=" + enabled(SlackBinding.findById(Long.valueOf(ids.get("slack"))))
                        + " telegram=" + enabled(TelegramBinding.findById(Long.valueOf(ids.get("telegram"))))
                        + " whatsapp=" + enabled(WhatsAppBinding.findById(Long.valueOf(ids.get("whatsapp"))))
                        + " channel=" + ChannelConfig.findByType(CHANNEL).enabled));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "slack    | {\"botToken\":\"xoxb-new\",\"signingSecret\":\"s\",\"agentId\":#free,\"enabled\":null}",
            "telegram | {\"botToken\":\"onoff-new-token\",\"telegramUserId\":\"42\",\"transport\":\"WEBHOOK\",\"agentId\":#free,\"enabled\":null}",
            "whatsapp | {\"phoneNumberId\":\"222\",\"accessToken\":\"t\",\"agentId\":#free,\"enabled\":null}",
    })
    void aNewBindingWithANullSwitchIsOnAsWithNone(String channel, String body) {
        var response = send("POST /api/channels/" + channel + "/bindings", body);

        assertIsOk(response);
        assertTrue(json(response).get("enabled").getAsBoolean());
    }

    @Test
    void anAgentUpdateWithEverySwitchNullChangesNone() {
        var before = switches(json(GET("/api/agents/" + ids.get("bound"))), AGENT_SWITCHES);

        var response = send("PUT /api/agents/#bound", "{" + allNull(AGENT_SWITCHES) + "}");

        assertIsOk(response);
        assertEquals(before, switches(json(response), AGENT_SWITCHES));
        assertEquals(Map.of("enabled", "true", "compressionCode", "false", "visionEnabled", "false", "audioEnabled", "true"),
                switches(json(response), List.of("enabled", "compressionCode", "visionEnabled", "audioEnabled")));
    }

    @Test
    void aNewAgentWithEverySwitchNullTakesTheDefaults() {
        var response = send("POST /api/agents",
                newAgent().replace("@", "\"serviceAgent\":null," + allNull(MEDIA_SWITCHES)));

        assertIsOk(response);
        assertEquals(Map.of("serviceAgent", "false"), switches(json(response), List.of("serviceAgent")));
        assertEquals(Set.of("true"), Set.copyOf(switches(json(response), MEDIA_SWITCHES).values()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "POST /api/evals/capture           | {\"suite\":\"no-such-suite\",\"agent\":\"onoff-bound\" | local     | 404 not_found No suite 'no-such-suite' in evals/suites",
            "POST /api/memories/evals/generate | {\"agentId\":\"#free\"                                 | dryRun    | 409 conflict Agent 'onoff-free' has no usable provider for question generation",
            "POST /api/metrics/loadtest        | {\"path\":\"nowhere\"                                  | toolAgent | 400 invalid_request path must be turn, stream or compare",
    })
    void anAbsentOrNullRunOptionIsOff(String route, String open, String key, String next) {
        assertEquals(next, answer(send(route, open + "}")));
        assertEquals(next, answer(send(route, open + ",\"" + key + "\":null}")));
    }

    @Test
    void aNullModelFlagIsStoredAsOffAndANullToolsFlagAsUnset() {
        assertIsOk(send("PUT /api/providers/" + PROVIDER + "/models/m1", "{\"name\":\"kept flags\"}"));
        assertEquals("supportsThinking=true supportsVision=true supportsTools=false", modelFlags());

        assertIsOk(send("PUT /api/providers/" + PROVIDER + "/models/m1",
                "{\"supportsThinking\":null,\"alwaysThinks\":null,\"supportsVision\":null,\"supportsTools\":null}"));

        assertEquals("supportsThinking=false supportsVision=false supportsTools=null", modelFlags());
    }

    // ===== Fixture =====

    private void seed() {
        ConfigService.set("provider." + PROVIDER + ".baseUrl", "https://llm.example.test/v1");
        ConfigService.set("provider." + PROVIDER + ".apiKey", "onoff-key");
        ConfigService.set(ProviderModelLists.key(PROVIDER), "[{\"id\":\"m1\",\"name\":\"M1\",\"supportsThinking\":true,"
                + "\"supportsVision\":true,\"supportsTools\":false}]");
        ProviderRegistry.refreshNow();
        Tx.run(() -> {
            var bound = agent("onoff-bound", PROVIDER);
            var slack = new SlackBinding();
            slack.botToken = "xoxb-bound";
            slack.signingSecret = "s";
            slack.transport = ChannelTransport.HTTP;
            keep("slack", bind(slack, bound));
            var tg = new TelegramBinding();
            tg.botToken = BOUND_TOKEN;
            tg.telegramUserId = "41";
            tg.transport = ChannelTransport.WEBHOOK;
            tg.webhookSecret = "ws-secret";
            tg.webhookBaseUrl = "https://example.com";
            keep("telegram", bind(tg, bound));
            var wa = new WhatsAppBinding();
            wa.transport = WhatsAppTransport.CLOUD_API;
            wa.phoneNumberId = "111";
            wa.accessToken = "t";
            keep("whatsapp", bind(wa, bound));
            var channel = new ChannelConfig();
            channel.channelType = CHANNEL;
            channel.configJson = "{\"note\":\"seeded\"}";
            channel.enabled = true;
            channel.save();
            var conversation = new Conversation();
            conversation.agent = bound;
            conversation.channelType = "web";
            conversation.peerId = "admin";
            conversation.save();
            keep("conversation", conversation.id);
            var task = new Task();
            task.agent = bound;
            task.name = "onoff-task";
            task.description = "seeded";
            task.type = Task.Type.CRON;
            task.cronExpression = "0 0 9 * * *";
            task.status = Task.Status.ACTIVE;
            task.paused = true;
            task.autoDeleteOnComplete = true;
            task.save();
            keep("task", task.id);

            var scrape = new ScrapeJob();
            scrape.agent = bound;
            scrape.url = "https://site.example.test/";
            scrape.options = "{\"url\":\"https://site.example.test/\"}";
            scrape.state = ScrapeJob.State.SUCCEEDED;
            scrape.save();
            keep("scrape", scrape.id);
            keep("bound", bound.id);
            keep("free", agent("onoff-free", "onoff-no-provider").id);
        });
    }

    private static Agent agent(String name, String provider) {
        var agent = new Agent();
        agent.name = name;
        agent.modelProvider = provider;
        agent.modelId = "m1";
        agent.enabled = true;
        agent.compressionEnabled = true;
        agent.compressionCode = false;
        agent.visionEnabled = false;
        agent.save();
        return agent;
    }

    private static Long bind(AgentBoundBinding binding, Agent agent) {
        binding.agent = agent;
        binding.enabled = true;
        binding.save();
        return binding.id;
    }

    private void keep(String name, Long id) {
        ids.put(name, String.valueOf(id));
    }

    private static boolean enabled(AgentBoundBinding binding) {
        return binding.enabled;
    }

    private Http.Response send(String route, String body) {
        for (var id : ids.entrySet()) {
            route = route.replace("#" + id.getKey(), id.getValue());
            body = body.replace("#" + id.getKey(), id.getValue());
        }
        var path = route.substring(route.indexOf(' ') + 1);
        if (path.equals("/api/metrics/loadtest") || path.equals("/api/evals/capture")) {
            return POST(loadtestRequest(), path, "application/json", body);
        }
        return switch (route.substring(0, route.indexOf(' '))) {
            case "PUT" -> PUT(path, "application/json", body);
            case "PATCH" -> PatchFixture.patch(newRequest(), path, body);
            default -> POST(path, "application/json", body);
        };
    }

    private static Http.Request loadtestRequest() {
        var request = newRequest();
        request.remoteAddress = "127.0.0.1";
        if (request.headers == null) request.headers = new HashMap<>();
        request.headers.put("x-loadtest-auth",
                new Http.Header("x-loadtest-auth", Play.configuration.getProperty("application.secret")));
        return request;
    }

    /** {@code "<status> <code> <message>"}, or the status alone for an answer that is no error envelope. */
    private static String answer(Http.Response response) {
        var text = getContent(response);
        if (response.status < 400 || !text.startsWith("{")) return String.valueOf(response.status);
        var error = JsonParser.parseString(text).getAsJsonObject();
        return response.status + " " + error.get("code").getAsString() + " " + error.get("message").getAsString();
    }

    private static JsonObject json(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static Map<String, String> switches(JsonObject agent, List<String> keys) {
        return keys.stream().collect(Collectors.toUnmodifiableMap(key -> key, key -> String.valueOf(agent.get(key))));
    }

    private static String allNull(List<String> keys) {
        return keys.stream().map(key -> "\"" + key + "\":null").collect(Collectors.joining(","));
    }

    private static String modelFlags() {
        var model = ProviderModelLists.read(PROVIDER).get(0).getAsJsonObject();
        return "supportsThinking=" + model.get("supportsThinking") + " supportsVision=" + model.get("supportsVision")
                + " supportsTools=" + model.get("supportsTools");
    }

    /** Every row of {@link #TABLES} as text, the columns in the database's order. */
    private static Map<String, List<String>> stored() throws SQLException {
        var out = new LinkedHashMap<String, List<String>>();
        try (var connection = DB.getDataSource().getConnection(); var statement = connection.createStatement()) {
            for (var table : TABLES) {
                var rows = new ArrayList<String>();
                try (var result = statement.executeQuery("SELECT * FROM " + table + " ORDER BY id")) {
                    while (result.next()) {
                        var row = new StringBuilder();
                        for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) {
                            row.append(result.getMetaData().getColumnName(i)).append('=').append(result.getString(i)).append(' ');
                        }
                        rows.add(row.toString());
                    }
                }
                out.put(table, rows);
            }
        }
        return out;
    }

    private static Object swapSlack(String field, Object next) throws ReflectiveOperationException {
        Field seam = SlackWebApi.class.getDeclaredField(field);
        seam.setAccessible(true);
        var previous = seam.get(null);
        seam.set(null, next);
        return previous;
    }
}
