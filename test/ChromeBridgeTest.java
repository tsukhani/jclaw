import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ChromeBridge;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static com.google.gson.JsonParser.parseString;

class ChromeBridgeTest extends UnitTest {

    private static String message(Runnable call) {
        try {
            call.run();
        } catch (ChromeBridge.BridgeException e) {
            return e.getMessage();
        }
        return "no exception";
    }

    private static JsonObject args(String json) {
        return parseString(json).getAsJsonObject();
    }

    @Test
    void aCallSendsTheActionAndArgumentsWithAnIdAndReturnsTheResult() throws Exception {
        var fake = new ChromeBridgeFixture.Fake(_ -> ChromeBridgeFixture.ok(parseString("{\"tabId\":7}")));
        ChromeBridgeFixture.with(fake, () -> {
            var result = ChromeBridge.call("navigate", args("{\"url\":\"https://example.com\"}"));

            assertEquals("{\"tabId\":7}", result.toString());
            assertEquals(1, fake.sent.size());
            var frame = fake.sent.getFirst();
            assertEquals("navigate", frame.get("action").getAsString());
            assertEquals("https://example.com", frame.get("url").getAsString());
            assertTrue(frame.has("id"));
        });
    }

    @Test
    void everyCallGetsItsOwnId() throws Exception {
        var fake = new ChromeBridgeFixture.Fake(_ -> ChromeBridgeFixture.ok(parseString("{}")));
        ChromeBridgeFixture.with(fake, () -> {
            ChromeBridge.call("tabs_list", new JsonObject());
            ChromeBridge.call("tabs_list", new JsonObject());

            assertNotEquals(fake.sent.get(0).get("id").getAsLong(), fake.sent.get(1).get("id").getAsLong());
        });
    }

    @Test
    void anErrorReplyBecomesAnExceptionCarryingItsMessage() throws Exception {
        var fake = new ChromeBridgeFixture.Fake(_ -> ChromeBridgeFixture.error("stale or unknown ref e3"));
        ChromeBridgeFixture.with(fake, () ->
                assertEquals("stale or unknown ref e3", message(() -> ChromeBridge.call("click", new JsonObject()))));
    }

    @Test
    void withNoExtensionAttachedACallSaysSo() {
        assertFalse(ChromeBridge.isConnected());
        assertEquals("The Chrome extension is not connected.",
                message(() -> ChromeBridge.call("tabs_list", new JsonObject())));
    }

    @Test
    void aSilentExtensionTimesTheCallOut() throws Exception {
        ChromeBridgeFixture.with(ChromeBridgeFixture.Fake.silent(), () ->
                assertEquals("The Chrome extension did not answer in time.",
                        message(() -> ChromeBridge.call("tabs_list", new JsonObject(), 100))));
    }

    @Test
    void disconnectingFailsACallThatIsWaiting() throws Exception {
        var fake = ChromeBridgeFixture.Fake.silent();
        ChromeBridgeFixture.with(fake, () -> {
            var outcome = new AtomicReference<String>();
            var done = new CountDownLatch(1);
            Thread.ofPlatform().start(() -> {
                outcome.set(message(() -> ChromeBridge.call("read", new JsonObject(), 10_000)));
                done.countDown();
            });
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, fake.sent.size(), "the call reached the extension"));

            ChromeBridge.detach(fake);

            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("The Chrome extension disconnected.", outcome.get());
            assertFalse(ChromeBridge.isConnected());
        });
    }

    @Test
    void aSecondExtensionReplacesTheFirstAndClosesIt() throws Exception {
        var first = ChromeBridgeFixture.Fake.silent();
        var second = new ChromeBridgeFixture.Fake(_ -> ChromeBridgeFixture.ok(parseString("{\"from\":\"second\"}")));
        ChromeBridgeFixture.with(first, () -> {
            ChromeBridge.attach(second);
            try {
                assertTrue(first.closed);
                assertEquals("{\"from\":\"second\"}", ChromeBridge.call("tabs_list", new JsonObject()).toString());
                assertTrue(first.sent.isEmpty());
            } finally {
                ChromeBridge.detach(second);
            }
        });
    }

    @Test
    void aReplyFromAConnectionThatIsNotTheLiveOneIsIgnored() throws Exception {
        var live = ChromeBridgeFixture.Fake.silent();
        var stranger = ChromeBridgeFixture.Fake.silent();
        ChromeBridgeFixture.with(live, () -> {
            var outcome = new AtomicReference<String>();
            var done = new CountDownLatch(1);
            Thread.ofPlatform().start(() -> {
                outcome.set(message(() -> ChromeBridge.call("read", new JsonObject(), 300)));
                done.countDown();
            });
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, live.sent.size(), "the call reached the extension"));

            ChromeBridge.onResult(stranger, args("{\"id\":" + live.sent.getFirst().get("id") + ",\"ok\":true,\"result\":{}}"));

            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("The Chrome extension did not answer in time.", outcome.get());
        });
    }
}
