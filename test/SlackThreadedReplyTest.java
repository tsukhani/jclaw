import agents.AgentRunner;
import channels.SlackChannel;
import com.sun.net.httpserver.HttpServer;
import models.Agent;
import models.SlackBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.Tx;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * JF-1403: a Slack message that waited, or that interrupted a reply, is answered in the thread it was sent in. One
 * conversation holds every thread of a Slack channel, so its reply would otherwise go to the channel's own flow.
 * Slack's Web API is a stand-in on 127.0.0.1 that records each call's form.
 */
class SlackThreadedReplyTest extends UnitTest {

    private static final String CHANNEL = "C1403";

    private final String token = "jf1403-bot-token-" + System.nanoTime();
    private final List<Map<String, String>> calls = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer server;
    private Agent agent;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            try {
                var form = new HashMap<String, String>();
                for (var field : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
                    int eq = field.indexOf('=');
                    if (eq > 0) form.put(field.substring(0, eq), URLDecoder.decode(field.substring(eq + 1), StandardCharsets.UTF_8));
                }
                calls.add(form);
                var body = "{\"ok\":true,\"ts\":\"1700.000900\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        SlackChannel.installForTest(token, "http://127.0.0.1:" + server.getAddress().getPort() + "/api/");
        agent = Tx.run(() -> {
            var a = AgentService.create("jf1403-agent", "openrouter", "gpt-4.1");
            var binding = new SlackBinding();
            binding.agent = a;
            binding.botToken = token;
            binding.signingSecret = "jf1403-signing-secret";
            binding.enabled = true;
            binding.save();
            return a;
        });
    }

    @AfterEach
    void teardown() throws Exception {
        try {
            SlackChannel.clearForTest(token);
        } finally {
            if (server != null) server.stop(0);
            threads.shutdownNow();
        }
    }

    private List<Map<String, String>> posts() {
        return calls.stream().filter(c -> c.containsKey("text")).toList();
    }

    @Test
    void aReplyToAMessageSentInAThreadGoesToThatThread() {
        AgentRunner.dispatchToChannel(agent, "slack", CHANNEL, "1700.000100", "The answer.");

        assertEquals(1, posts().size(), "calls=" + calls);
        assertEquals(CHANNEL, posts().getFirst().get("channel"));
        assertEquals("1700.000100", posts().getFirst().get("thread_ts"));
    }

    @Test
    void aReplyToAMessageInTheChannelsOwnFlowGoesThereWithNoThread() {
        AgentRunner.dispatchToChannel(agent, "slack", CHANNEL, "", "The answer.");

        assertEquals(1, posts().size(), "calls=" + calls);
        assertFalse(posts().getFirst().containsKey("thread_ts"), posts().getFirst().toString());
    }

    @Test
    void aQueuedMessagesReplyTargetIsTheThreadItWasSentIn() {
        var message = new ConversationQueue.QueuedMessage("Q", "slack", CHANNEL, agent, false, List.of(), null, true,
                "U42", null, null, null, null, "1700.000200");

        var target = ConversationQueue.replyTarget(message);
        assertNotNull(target);
        assertTrue(target.test("The answer."));

        assertEquals("1700.000200", posts().getFirst().get("thread_ts"), "calls=" + calls);
    }
}
