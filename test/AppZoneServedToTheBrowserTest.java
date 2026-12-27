import com.google.gson.JsonParser;
import models.Conversation;
import models.Task;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTopics;
import services.TimezoneResolver;
import services.Tx;
import services.database.DatabaseService;
import utils.AppClock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * JF-1449: every endpoint that gives the frontend the zone Settings shows times in gives an id the browser's
 * {@code Intl.DateTimeFormat} takes. Intl throws RangeError for ids Java parses that no IANA name matches, such as
 * {@code UTC+08:00} and {@code GMT+08:00}, and Chat Cost's billing-period row failed to render on one.
 */
class AppZoneServedToTheBrowserTest extends FunctionalTest {

    private static final String APP_ZONE = TimezoneResolver.APP_CONFIG_KEY;
    private static final String TASKS_ZONE = TimezoneResolver.CONFIG_KEY;

    private static final String[] FIELDS = {
        "GET /api/router/status timezone",
        "GET /api/conversations/{id}/queue timezone",
        "GET /api/conversations/{id}/outline timezone",
        "GET /api/system/database timezone",
        "GET /api/timezones appDefault",
        "GET /api/timezones default",
        "GET /api/tasks/{id} effectiveTimezone",
    };

    @TempDir
    Path tmp;

    private @Nullable String savedAppZone;
    private @Nullable String savedTasksZone;
    private long conversationId;
    private long taskId;

    @BeforeEach
    void setUp() throws Exception {
        savedAppZone = Tx.run(() -> ConfigService.get(APP_ZONE));
        savedTasksZone = Tx.run(() -> ConfigService.get(TASKS_ZONE));
        Tx.run(() -> {
            ConfigService.delete(APP_ZONE);
            ConfigService.delete(TASKS_ZONE);
        });
        // The database status reads these folders and probes the database; the test's own keep it off the JVM's.
        DatabaseService.dataDirForTest = Files.createDirectories(tmp.resolve("data"));
        DatabaseService.backupsDirForTest = Files.createDirectories(tmp.resolve("backups"));
        DatabaseService.probeForTest = () -> null;
        AuthFixture.seedAdminPassword("changeme");
        clearCookies();
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
        var seeded = Tx.run(() -> {
            var agent = AgentService.create("jf1449-" + UUID.randomUUID().toString().substring(0, 12), "openrouter",
                    "gpt-4.1");
            Conversation conversation = ConversationService.create(agent, "web", "admin");
            var task = new Task();
            task.agent = agent;
            task.name = "jf1449-task";
            task.type = Task.Type.CRON;
            task.status = Task.Status.ACTIVE;
            task.cronExpression = "0 0 9 * * *";
            task.scheduledAt = AppClock.now();
            task.save();
            return new long[] {conversation.id, task.id};
        });
        conversationId = seeded[0];
        taskId = seeded[1];
    }

    @AfterEach
    void tearDown() {
        ConversationQueue.forgetForTest(conversationId);
        ConversationTopics.forget(conversationId);
        DatabaseService.dataDirForTest = null;
        DatabaseService.backupsDirForTest = null;
        DatabaseService.probeForTest = null;
        Tx.run(() -> {
            restore(APP_ZONE, savedAppZone);
            restore(TASKS_ZONE, savedTasksZone);
        });
        clearCookies();
    }

    @Test
    void anOffsetAppTimezoneSavedBeforeTheWriteCheckIsServedAsItsSignAndHoursAndMinutes() {
        // ConfigService.set skips the write check, as a value an install saved before it did.
        Tx.run(() -> ConfigService.set(APP_ZONE, "UTC+8"));

        assertEquals(everyEndpointServing("+08:00"), servedZones());
    }

    @Test
    void aJvmDefaultZoneOfGmtPlusEightIsServedAsItsSignAndHoursAndMinutes() {
        var jvmDefault = TimeZone.getDefault();
        // What -Duser.timezone=GMT+08:00 makes it.
        TimeZone.setDefault(TimeZone.getTimeZone("GMT+08:00"));
        try {
            assertEquals(everyEndpointServing("+08:00"), servedZones());
        } finally {
            TimeZone.setDefault(jvmDefault);
        }
    }

    @Test
    void utcSavedAsUtIsServedAsUtc() {
        Tx.run(() -> ConfigService.set(APP_ZONE, "UT"));

        assertEquals(everyEndpointServing("UTC"), servedZones());
    }

    @Test
    void anIanaAppTimezoneIsServedAsItIs() {
        // Neither UTC nor +08, the zones the suite runs in, so the JVM's own zone cannot answer for it.
        Tx.run(() -> ConfigService.set(APP_ZONE, "Pacific/Chatham"));

        assertEquals(everyEndpointServing("Pacific/Chatham"), servedZones());
    }

    @Test
    void savingAnOffsetAppTimezoneIsRefusedAndTheZoneInForceStays() {
        Tx.run(() -> ConfigService.set(APP_ZONE, "Asia/Kuala_Lumpur"));

        var response = POST("/api/config", "application/json", "{\"key\":\"app.timezone\",\"value\":\"UTC+8\"}");

        assertStatus(403, response);
        assertEquals("Invalid timezone 'UTC+8'. Use an IANA name from GET /api/timezones, such as 'Asia/Kuala_Lumpur' "
                        + "or 'UTC'. An offset such as 'UTC+8' or '+08:00' is not accepted.",
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString());
        assertEquals("Asia/Kuala_Lumpur", Tx.run(() -> ConfigService.get(APP_ZONE)));
    }

    @Test
    void anOffsetTasksDefaultTimezoneSavedBeforeTheWriteCheckIsServedAsItsSignAndHoursAndMinutes() {
        Tx.run(() -> {
            ConfigService.set(APP_ZONE, "Pacific/Chatham");
            ConfigService.set(TASKS_ZONE, "UTC+8");
        });

        var expected = everyEndpointServing("Pacific/Chatham");
        expected.put("GET /api/timezones default", "+08:00");
        expected.put("GET /api/tasks/{id} effectiveTimezone", "+08:00");
        assertEquals(expected, servedZones());
    }

    @Test
    void aTaskZoneSavedAsAnOffsetBeforeTheWriteCheckIsServedAsItsSignAndHoursAndMinutes() {
        Tx.run(() -> {
            ConfigService.set(APP_ZONE, "Pacific/Chatham");
            Task task = Task.findById(taskId);
            task.timezone = "UTC+08:00";
            task.save();
        });

        var view = JsonParser.parseString(getContent(GET("/api/tasks/" + taskId))).getAsJsonObject();
        assertEquals("UTC+08:00", view.get("timezone").getAsString());
        assertEquals("+08:00", view.get("effectiveTimezone").getAsString());
    }

    @Test
    void savingAnOffsetTasksDefaultTimezoneIsRefusedAndTheZoneInForceStays() {
        Tx.run(() -> ConfigService.set(TASKS_ZONE, "Asia/Tokyo"));

        var response = POST("/api/config", "application/json",
                "{\"key\":\"tasks.defaultTimezone\",\"value\":\"UTC+8\"}");

        assertStatus(403, response);
        assertEquals("Invalid timezone 'UTC+8'. Use an IANA name from GET /api/timezones, such as 'Asia/Kuala_Lumpur' "
                        + "or 'UTC'. An offset such as 'UTC+8' or '+08:00' is not accepted.",
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString());
        assertEquals("Asia/Tokyo", Tx.run(() -> ConfigService.get(TASKS_ZONE)));
    }

    @Test
    void savingAnIanaTasksDefaultTimezoneStoresIt() {
        Tx.run(() -> ConfigService.set(TASKS_ZONE, "Asia/Tokyo"));

        var response = POST("/api/config", "application/json",
                "{\"key\":\"tasks.defaultTimezone\",\"value\":\"Asia/Kuala_Lumpur\"}");

        assertIsOk(response);
        assertEquals("Asia/Kuala_Lumpur", Tx.run(() -> ConfigService.get(TASKS_ZONE)));
        assertEquals("Asia/Kuala_Lumpur", field("/api/timezones", "default"));
    }

    private static Map<String, String> everyEndpointServing(String id) {
        return Arrays.stream(FIELDS).collect(Collectors.toMap(Function.identity(), _ -> id, (_, last) -> last,
                LinkedHashMap::new));
    }

    private Map<String, String> servedZones() {
        var conversation = "/api/conversations/" + conversationId;
        var served = new LinkedHashMap<String, String>();
        served.put(FIELDS[0], field("/api/router/status", "timezone"));
        served.put(FIELDS[1], field(conversation + "/queue", "timezone"));
        served.put(FIELDS[2], field(conversation + "/outline", "timezone"));
        served.put(FIELDS[3], field("/api/system/database", "timezone"));
        served.put(FIELDS[4], field("/api/timezones", "appDefault"));
        served.put(FIELDS[5], field("/api/timezones", "default"));
        served.put(FIELDS[6], field("/api/tasks/" + taskId, "effectiveTimezone"));
        return served;
    }

    private static String field(String path, String name) {
        var response = GET(path);
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject().get(name).getAsString();
    }

    private static void restore(String key, @Nullable String value) {
        if (value == null) ConfigService.delete(key);
        else ConfigService.set(key, value);
    }
}
