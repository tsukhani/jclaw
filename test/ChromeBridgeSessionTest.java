import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.ChromeBridgeToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import services.ChromeBridge;
import services.ChromeBridgePairing;
import services.ChromeBridgeSession;
import utils.AppClock;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class ChromeBridgeSessionTest extends TransactionalUnitTest {

    private static final String READY = "{\"type\":\"ready\"}";
    private static final String REFUSED = "{\"type\":\"error\",\"message\":\"pairing token refused\"}";

    /** Records every frame the server writes, so a test reads exactly what the extension would. */
    private static class Recording implements ChromeBridge.Transport {
        final List<String> frames = new CopyOnWriteArrayList<>();
        volatile boolean closed;

        @Override
        public void send(String frame) {
            frames.add(frame);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @BeforeEach
    @AfterEach
    void clear() {
        ChromeBridgeToken.deleteAll();
    }

    private static String hello(String token) {
        return "{\"type\":\"hello\",\"token\":\"" + token + "\"}";
    }

    @Test
    void aHelloWithTheRightTokenMakesTheSocketTheLiveBridge() {
        var token = ChromeBridgePairing.mint();
        var wire = new Recording();
        var session = new ChromeBridgeSession(wire);

        session.onText(hello(token));

        assertTrue(session.authenticated());
        assertEquals(List.of(READY), wire.frames);
        assertFalse(wire.closed);
        assertTrue(ChromeBridge.isConnected());
        session.closed();
        assertFalse(ChromeBridge.isConnected());
    }

    @Test
    void aWrongTokenIsRefusedAndTheSocketClosed() {
        ChromeBridgePairing.mint();
        var wire = new Recording();
        var session = new ChromeBridgeSession(wire);

        session.onText(hello("jcl_not-the-token"));

        assertFalse(session.authenticated());
        assertEquals(List.of(REFUSED), wire.frames);
        assertTrue(wire.closed);
        assertFalse(ChromeBridge.isConnected());
    }

    @Test
    void aRevokedTokenIsRefused() {
        var token = ChromeBridgePairing.mint();
        ChromeBridgePairing.revoke();
        var wire = new Recording();

        new ChromeBridgeSession(wire).onText(hello(token));

        assertEquals(List.of(REFUSED), wire.frames);
        assertTrue(wire.closed);
    }

    /** The revoke lands after the token passed its check and before the connection is up, so nothing is there to close. */
    @Test
    void aPairingRevokedWhileItsBrowserConnectsDoesNotLeaveItConnected() {
        var token = ChromeBridgePairing.mint();
        var earlier = new Recording() {
            @Override
            public void close() {
                var row = ChromeBridgeToken.findActiveByPlaintext(token);
                row.revokedAt = AppClock.now();
                row.save();
            }
        };
        ChromeBridge.attach(earlier);
        var wire = new Recording();
        var session = new ChromeBridgeSession(wire);

        session.onText(hello(token));

        assertFalse(session.authenticated());
        assertEquals(List.of(REFUSED), wire.frames);
        assertTrue(wire.closed);
        assertFalse(ChromeBridge.isConnected());
    }

    @Test
    void aFirstFrameThatIsNotAHelloClosesTheSocketWithoutAnswering() {
        var token = ChromeBridgePairing.mint();
        var wire = new Recording();
        var session = new ChromeBridgeSession(wire);

        session.onText("{\"type\":\"ping\",\"token\":\"" + token + "\"}");

        assertFalse(session.authenticated());
        assertEquals(List.of(REFUSED), wire.frames);
        assertTrue(wire.closed);
    }

    @Test
    void malformedJsonClosesTheSocket() {
        var wire = new Recording();

        new ChromeBridgeSession(wire).onText("not json");

        assertTrue(wire.closed);
        assertTrue(wire.frames.isEmpty());
    }

    @Test
    void aTokenThatIsNotAStringIsRefused() {
        ChromeBridgePairing.mint();
        var wire = new Recording();

        new ChromeBridgeSession(wire).onText("{\"type\":\"hello\",\"token\":12345}");

        assertEquals(List.of(REFUSED), wire.frames);
        assertTrue(wire.closed);
    }

    @Test
    void anAuthenticatedPingGetsAPong() {
        var token = ChromeBridgePairing.mint();
        var wire = new Recording();
        var session = new ChromeBridgeSession(wire);
        session.onText(hello(token));

        session.onText("{\"type\":\"ping\"}");

        assertEquals(List.of(READY, "{\"type\":\"pong\"}"), wire.frames);
        session.closed();
    }

    @Test
    void aResultFrameReachesTheCallWaitingForIt() throws Exception {
        var token = ChromeBridgePairing.mint();
        var wire = new Recording();
        var session = new ChromeBridgeSession(wire);
        session.onText(hello(token));
        var answer = new AtomicReference<String>();
        var done = new CountDownLatch(1);
        Thread.ofPlatform().start(() -> {
            answer.set(ChromeBridge.call("tabs_list", new JsonObject(), 10_000).toString());
            done.countDown();
        });
        AwaitFixture.await().untilAsserted(() -> assertEquals(2, wire.frames.size(), "the call reached the wire"));
        var id = JsonParser.parseString(wire.frames.get(1)).getAsJsonObject().get("id").getAsLong();

        session.onText("{\"id\":" + id + ",\"ok\":true,\"result\":[{\"id\":9}]}");

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("[{\"id\":9}]", answer.get());
        session.closed();
    }

    @Test
    void expiryClosesASocketThatNeverSaidHelloAndSparesOneThatDid() {
        var token = ChromeBridgePairing.mint();
        var silent = new Recording();
        new ChromeBridgeSession(silent).expireIfUnauthenticated();
        assertTrue(silent.closed);

        var live = new Recording();
        var session = new ChromeBridgeSession(live);
        session.onText(hello(token));
        session.expireIfUnauthenticated();
        assertFalse(live.closed);
        session.closed();
    }
}
