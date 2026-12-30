import channels.WhatsAppCobaltRunner;
import channels.WhatsAppCobaltSession;
import channels.WhatsAppCobaltSession.Pairing;
import it.auties.whatsapp.api.QrHandler;
import it.auties.whatsapp.api.Whatsapp;
import it.auties.whatsapp.model.info.ChatMessageInfo;
import it.auties.whatsapp.model.info.ChatMessageInfoBuilder;
import it.auties.whatsapp.model.jid.Jid;
import it.auties.whatsapp.model.message.model.ChatMessageKeyBuilder;
import it.auties.whatsapp.model.message.model.MessageContainer;
import it.auties.whatsapp.model.message.standard.TextMessageBuilder;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.AgentService;
import services.AtomicDirSwap;
import services.EventLogger;
import services.Tx;
import utils.TestJvm;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Unit coverage for the side-effect-free seams of the Cobalt session + runner (JCLAW-448/449), for the test mode
 * that keeps every session from reaching WhatsApp (JF-1265), and for a paired session that ends: what ends one, and what
 * the runner puts in its place (JF-45). {@code WhatsAppPairingTimeoutTest} drives a pairing.
 */
class WhatsAppCobaltSessionTest extends UnitTest {

    private static final String CHECK = "whatsapp.cobalt.connectionCheckMs";
    private static final String FIRST_WAIT = "channels.reconnect.firstWaitMs";
    private static final Jid PAIRED = Jid.of("15551230000@s.whatsapp.net");

    /** Holds the looks at a session's connection and the waits before a replacement, in the order they were asked for. */
    private final HeldBotRetries held = new HeldBotRetries();
    private final Map<String, String> savedSettings = new HashMap<>();
    private final List<Long> bindings = new ArrayList<>();

    @BeforeEach
    void setup() {
        set(CHECK, "30000");
        set(FIRST_WAIT, "15000");
        held.hold();
    }

    @AfterEach
    void teardown() throws IOException {
        held.release();
        WhatsAppCobaltRunner.stop();
        savedSettings.forEach((key, value) -> {
            if (value == null) Play.configuration.remove(key);
            else Play.configuration.setProperty(key, value);
        });
        for (var id : bindings) {
            AtomicDirSwap.deleteRecursive(new WhatsAppCobaltSession(id).sessionDir());
            Tx.run(() -> {
                WhatsAppBinding b = WhatsAppBinding.findById(id);
                if (b != null) b.delete();
            });
        }
    }

    @Test
    void sessionUuidIsDeterministicPerBinding() {
        var a1 = new WhatsAppCobaltSession(42L);
        var a2 = new WhatsAppCobaltSession(42L);
        // Same binding id → same on-disk session UUID across restarts, so resume
        // always finds the same serialized store.
        assertEquals(a1.sessionUuid(), a2.sessionUuid());
    }

    @Test
    void sessionUuidDiffersAcrossBindings() {
        var a = new WhatsAppCobaltSession(1L);
        var b = new WhatsAppCobaltSession(2L);
        assertNotSame(a.sessionUuid(), b.sessionUuid());
        assertNotEquals(b.sessionUuid(), a.sessionUuid());
    }

    @Test
    void sessionDirIsPerBindingUnderTheTestRoot() {
        // Never the live data/whatsapp-cobalt: test bindings' sessions there hung the live bindings that took their ids.
        var root = Play.applicationPath.toPath().resolve("tmp/test-whatsapp-cobalt/" + TestJvm.number());
        assertEquals(root.resolve("7"), new WhatsAppCobaltSession(7L).sessionDir());
        assertEquals(root.resolve("8"), new WhatsAppCobaltSession(8L).sessionDir());
    }

    @Test
    void withNoRootSetOrABlankOneTheSessionDirIsWhereExistingInstallsKeepIt() {
        var key = WhatsAppCobaltSession.SESSION_ROOT_PROPERTY;
        var saved = Play.configuration.getProperty(key);
        var expected = Play.applicationPath.toPath().resolve("data/whatsapp-cobalt").resolve("7");
        try {
            Play.configuration.remove(key);
            assertEquals(expected, new WhatsAppCobaltSession(7L).sessionDir());
            Play.configuration.setProperty(key, "  ");
            assertEquals(expected, new WhatsAppCobaltSession(7L).sessionDir());
        } finally {
            if (saved == null) Play.configuration.remove(key);
            else Play.configuration.setProperty(key, saved);
        }
    }

    @Test
    void inTestModeASessionWithNoStandInConnectsNowhere() {
        var binding = new WhatsAppBinding();
        binding.id = -1265L;
        binding.transport = WhatsAppTransport.WHATSAPP_WEB;
        binding.enabled = true;
        try {
            var logged = EventLogger.captureForTest(() -> WhatsAppCobaltRunner.register(binding));

            assertEquals(List.of("WhatsApp-Web connection for binding -1265 skipped in test mode",
                            "WhatsApp-Web session registered for binding -1265"),
                    logged.stream().map(EventLogger.Captured::message).toList());
            assertTrue(WhatsAppCobaltRunner.activeBindingIds().contains(-1265L));
            assertNull(WhatsAppCobaltRunner.session(-1265L).whatsapp());
            assertFalse(Files.exists(new WhatsAppCobaltSession(-1265L).sessionDir()));
        } finally {
            WhatsAppCobaltRunner.stop();
        }
    }

    @Test
    void freshSessionIsNotConnectedAndIsNotPaired() {
        var session = new WhatsAppCobaltSession(99L);
        assertFalse(session.isConnected());
        assertNull(session.pairedJid());
        assertNull(session.whatsapp());
        assertNull(session.recentMessage("anything"));
        assertEquals(99L, session.bindingId());
    }

    @Test
    void runnerLookupsForUnknownBindingAreEmpty() {
        // Read-only lookups against a binding the runner has never opened: must be
        // null/false without mutating the global registry.
        long unknown = -987654321L;
        assertNull(WhatsAppCobaltRunner.pendingQr(unknown));
        assertNull(WhatsAppCobaltRunner.session(unknown));
        assertFalse(WhatsAppCobaltRunner.isPaired(unknown));
        assertNull(WhatsAppCobaltRunner.session(null));
    }

    @Test
    void selfOriginatedMessagesAreDroppedBeforeCaching() {
        // JCLAW-450 C1: Cobalt syncs the paired account's OWN sent messages back as
        // inbound (fromMe=true). They must be dropped at the top of the handler —
        // never cached, parsed, or dispatched — or the bot would loop on its own
        // replies. The drop returns before any DB/connection touch.
        var session = new WhatsAppCobaltSession(99L);
        session.onNewChatMessage(info("SELF-1", true));
        assertNull(session.recentMessage("SELF-1"), "a fromMe frame must not be cached (dropped)");
    }

    @Test
    void inboundMessagesFromOthersAreCached() {
        // The converse: a genuine inbound (fromMe=false) IS cached for later media
        // download — proving the drop is specific to fromMe, not a blanket no-op.
        var session = new WhatsAppCobaltSession(99L);
        session.onNewChatMessage(info("USER-1", false));
        assertNotNull(session.recentMessage("USER-1"), "a genuine inbound message must be cached");
    }

    // ===== JF-45: a paired session that ends =====

    @Test
    void aSessionWhoseConnectFailsIsTerminatedAndTheNextReconcileReplacesIt() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        withCobalt(cobalt, () -> {
            cobalt.failure = new ConnectException("Connection refused");
            WhatsAppCobaltRunner.register(binding);
            var dead = WhatsAppCobaltRunner.session(binding.id);
            assertTrue(dead.isTerminated());

            cobalt.failure = null;
            WhatsAppCobaltRunner.reconcile();

            assertNotSame(dead, WhatsAppCobaltRunner.session(binding.id));
            assertFalse(WhatsAppCobaltRunner.session(binding.id).isTerminated());
            assertEquals(List.of(wa, wa), cobalt.resumed);
        });
    }

    @Test
    void aReconcileLeavesALiveSessionAlone() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(wa, PAIRED);
            var live = WhatsAppCobaltRunner.session(binding.id);

            WhatsAppCobaltRunner.reconcile();

            assertSame(live, WhatsAppCobaltRunner.session(binding.id));
            assertEquals(List.of(wa), cobalt.resumed);
        });
    }

    @Test
    void aSessionWhoseSocketStaysDownAfterADisconnectIsReplacedExactlyOnce() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        var logged = messagesFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(wa, PAIRED);
            var dead = WhatsAppCobaltRunner.session(binding.id);

            CobaltSocket.isClosedByCobalt(wa);
            held.fire();
            assertFalse(dead.isTerminated(), "terminated before Cobalt had its chance to reconnect");
            held.fire();
            assertTrue(dead.isTerminated());
            assertEquals(List.of(30_000L, 30_000L, 15_000L), held.waits());

            held.fire();
            assertNotSame(dead, WhatsAppCobaltRunner.session(binding.id));
            CobaltSocket.logsIn(wa, PAIRED);
            held.fire();
            held.fire();
            assertFalse(WhatsAppCobaltRunner.session(binding.id).isTerminated());
            assertEquals(List.of(wa, wa), cobalt.resumed);
        }));

        assertEquals(List.of("WhatsApp-Web session for binding " + binding.id
                        + " ended: its connection was lost; JClaw opens a new one in 15 s",
                "WhatsApp-Web session replaced for binding " + binding.id),
                logged.stream().filter(m -> m.contains("ended") || m.contains("replaced")).toList());
    }

    @Test
    void aSocketWhatsAppClosesInSilenceIsFoundAndReplaced() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        var logged = messagesFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(wa, PAIRED);
            CobaltSocket.isClosedByWhatsApp(wa);

            IntStream.range(0, 3).forEach(_ -> held.fire());

            assertEquals(List.of(wa, wa), cobalt.resumed);
        }));

        assertEquals(List.of(), logged.stream().filter(m -> m.contains("DISCONNECTED")).toList(),
                "Cobalt told a listener, so this no longer checks a silent close");
    }

    @Test
    void aConnectionCobaltBringsBackByTheNextLookIsKept() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(wa, PAIRED);
            var session = WhatsAppCobaltRunner.session(binding.id);

            IntStream.range(0, 3).forEach(_ -> {
                CobaltSocket.isClosedByWhatsApp(wa);
                held.fire();
                CobaltSocket.opens(wa);
                held.fire();
            });

            assertFalse(session.isTerminated());
            assertSame(session, WhatsAppCobaltRunner.session(binding.id));
            assertEquals(List.of(wa), cobalt.resumed);
        });
    }

    @Test
    void aSessionThatLogsInAgainWhileItWaitsForItsReplacementIsKeptAndStillWatched() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(wa, PAIRED);
            var session = WhatsAppCobaltRunner.session(binding.id);
            CobaltSocket.isClosedByWhatsApp(wa);
            held.fire();
            held.fire();
            assertTrue(session.isTerminated());

            CobaltSocket.logsIn(wa, PAIRED);
            assertFalse(session.isTerminated());
            held.fire();
            assertSame(session, WhatsAppCobaltRunner.session(binding.id));
            assertEquals(List.of(wa), cobalt.resumed);

            CobaltSocket.isClosedByWhatsApp(wa);
            held.fire();
            held.fire();
            assertTrue(session.isTerminated());
        });
    }

    @Test
    void eachReplacementThatFailsTooWaitsTwiceAsLongUpToFiveMinutesUntilOneStaysUp() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        withCobalt(cobalt, () -> {
            cobalt.failure = new ConnectException("Connection refused");
            WhatsAppCobaltRunner.register(binding);
            IntStream.range(1, 7).forEach(failures -> {
                awaitWaits(failures);
                held.fire();
            });
            awaitWaits(7);
            assertEquals(List.of(15_000L, 30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L), held.waits());

            cobalt.failure = null;
            held.fire();
            CobaltSocket.logsIn(wa, PAIRED);
            held.fire();
            CobaltSocket.isClosedByWhatsApp(wa);
            held.fire();
            held.fire();
            assertEquals(List.of(30_000L, 30_000L, 30_000L, 15_000L), held.waits().subList(7, 11));
        });
    }

    @Test
    void aFailedConnectIsLoggedWithItsCauseAndTheWait() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        var logged = messagesFor(binding, () -> withCobalt(cobalt, () -> {
            cobalt.failure = new IllegalStateException("wrapped", new ConnectException("Connection refused"));
            WhatsAppCobaltRunner.register(binding);
            awaitWaits(1);
        }));

        assertEquals(List.of("WhatsApp-Web session for binding " + binding.id
                        + " ended: it could not connect: Connection refused; JClaw opens a new one in 15 s"),
                logged.stream().filter(m -> m.contains("ended")).toList());
    }

    @Test
    void aBindingTurnedOffWhileItsSessionWaitsGetsNoReplacement() {
        assertNoReplacementAfter(binding -> Tx.run(() -> {
            WhatsAppBinding b = WhatsAppBinding.findById(binding.id);
            b.enabled = false;
            b.save();
        }));
    }

    @Test
    void aBindingDeletedWhileItsSessionWaitsGetsNoReplacement() {
        assertNoReplacementAfter(binding -> Tx.run(() -> {
            WhatsAppBinding b = WhatsAppBinding.findById(binding.id);
            b.delete();
        }));
    }

    @Test
    void aStoppedRunnerReplacesNothing() {
        assertNoReplacementAfter(_ -> WhatsAppCobaltRunner.stop());
    }

    /** {@code change}, made while a session that could not connect waits, leaves the binding with no session at all. */
    private void assertNoReplacementAfter(Consumer<WhatsAppBinding> change) {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        withCobalt(cobalt, () -> {
            cobalt.failure = new ConnectException("Connection refused");
            WhatsAppCobaltRunner.register(binding);
            awaitWaits(1);

            change.accept(binding);
            held.fire();

            assertNull(WhatsAppCobaltRunner.session(binding.id));
            assertEquals(List.of(wa), cobalt.resumed);
            assertEquals(List.of(15_000L), held.waits());
        });
    }

    /** JClaw marks itself as stopping before it stops the runner, and a replacement can come due in between. */
    @Test
    void aReplacementThatComesDueOnceJClawIsStoppingOpensNothing() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        withCobalt(cobalt, () -> {
            cobalt.failure = new ConnectException("Connection refused");
            WhatsAppCobaltRunner.register(binding);
            awaitWaits(1);

            EventLogger.markShuttingDown();
            try {
                held.fire();
            } finally {
                EventLogger.clear();
            }

            assertEquals(List.of(wa), cobalt.resumed);
        });
    }

    @Test
    void anUnlinkedDeviceLosesItsPairingAndPairsAnewOnce() {
        var binding = seedPairedBinding();
        var wa = cobaltOnDisk(binding);
        var cobalt = new FakeCobalt(() -> wa);
        CobaltSocket.isKeptByCobalt(wa);
        wa.keys().setRegistered(true);
        wa.keys().serialize(false);
        var keys = keysOf(binding);
        assertTrue(Files.exists(keys), "Cobalt wrote no keys, so their removal would prove nothing");

        var logged = messagesFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(wa, PAIRED);
            assertEquals(PAIRED.toString(), storedPairedJid(binding));
            var unlinked = WhatsAppCobaltRunner.session(binding.id);

            CobaltSocket.isUnlinked(wa);

            AwaitFixture.await().untilAsserted(() -> assertTrue(unlinked.isTerminated()));
            assertNull(storedPairedJid(binding));
            awaitWaits(2);
            assertEquals(List.of(30_000L, 15_000L), held.waits());
            assertNotSame(wa, unlinked.builderForTest(binding).unregistered(QrHandler.toPlainString(_ -> { })),
                    "Cobalt would hand the new pairing the unlinked instance");

            held.fire();
            held.fire();
            assertEquals(1, cobalt.pairings.size());
            assertEquals(List.of(wa), cobalt.resumed);
        }));

        assertEquals(List.of("WhatsApp-Web session for binding " + binding.id
                        + " ended: WhatsApp unlinked the device or banned the number; JClaw opens a new one in 15 s",
                "WhatsApp-Web session replaced for binding " + binding.id),
                logged.stream().filter(m -> m.contains("ended") || m.contains("replaced")).toList());
    }

    @Test
    void theInstanceOfAnUnlinkedDeviceTouchesTheFolderNoMore() throws IOException {
        var binding = seedPairedBinding();
        var wa = cobaltOnDisk(binding);
        var cobalt = new FakeCobalt(() -> wa);
        wa.keys().setRegistered(true);

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(wa, PAIRED);
            var unlinked = WhatsAppCobaltRunner.session(binding.id);
            CobaltSocket.isUnlinked(wa);
            AwaitFixture.await().untilAsserted(() -> assertTrue(unlinked.isTerminated()));
        });
        var folder = new WhatsAppCobaltSession(binding.id).sessionDir();
        AtomicDirSwap.deleteRecursive(folder);

        // Changed, as Cobalt writes no keys it has written before.
        wa.keys().setRegistered(false);
        wa.keys().serialize(false);
        wa.store().serialize(false);
        assertFalse(Files.exists(folder), "the unlinked instance wrote its keys again");

        var next = cobaltOnDisk(binding);
        next.keys().setRegistered(true);
        next.keys().serialize(false);
        var written = keysOf(binding);
        assertTrue(Files.exists(written));
        wa.store().deleteSession();
        assertTrue(Files.exists(written), "the unlinked instance deleted its successor's session");
    }

    @Test
    void aPairingWhatsAppRefusesIsLeftToThePairingsOwnRetry() {
        var binding = seedBinding(null);
        var wa = cobaltOnDisk(binding);
        var cobalt = new FakeCobalt(() -> null);
        cobalt.pairsOn = wa;

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.opens(wa);
            CobaltSocket.isUnlinked(wa);

            AwaitFixture.await().untilAsserted(() -> assertNotNull(WhatsAppCobaltRunner.pairingProblem(binding.id)));
            assertEquals(2, cobalt.pairings.size());
            assertEquals(List.of(), held.waits());
        });
    }

    @Test
    void anInstanceStuckInItsHandshakeIsLeftBehindForANewOne() {
        var binding = seedPairedBinding();
        var stuck = CobaltSocket.unconnected();
        var fresh = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> stuck, () -> fresh);

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.sticksInItsHandshake(stuck);
            IntStream.range(0, 3).forEach(_ -> held.fire());
            assertEquals(List.of(stuck, fresh), cobalt.resumed);
            CobaltSocket.logsIn(fresh, PAIRED);

            CobaltSocket.logsIn(stuck, Jid.of("15559990000@s.whatsapp.net"));

            assertFalse(stuck.isConnected(), "two connections of one device make WhatsApp close each in turn");
            assertTrue(fresh.isConnected());
            assertEquals(PAIRED, WhatsAppCobaltRunner.session(binding.id).pairedJid());
        });
    }

    @Test
    void aConnectionThatLogsInAfterItsBindingWasTurnedOffIsClosed() {
        var wa = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(() -> wa);
        var binding = seedPairedBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            WhatsAppCobaltRunner.stop();

            CobaltSocket.logsIn(wa, PAIRED);

            assertFalse(wa.isConnected());
        });
    }

    // --- helpers ---

    /** Stands in for Cobalt: a resume gets the next instance of {@code stored}, a pairing {@link #pairsOn}. */
    private static final class FakeCobalt implements WhatsAppCobaltSession.ConnectionForTest {
        final List<Whatsapp> resumed = new CopyOnWriteArrayList<>();
        final List<Pairing> pairings = new CopyOnWriteArrayList<>();
        /** What every connect fails with, null while they open. */
        volatile Exception failure;
        volatile Whatsapp pairsOn;
        private final Queue<Supplier<Whatsapp>> stored;

        @SafeVarargs
        FakeCobalt(Supplier<Whatsapp>... stored) {
            this.stored = new ArrayDeque<>(List.of(stored));
        }

        @Override
        public Whatsapp connect(Pairing pairing) {
            pairings.add(pairing);
            return pairsOn;
        }

        @Override
        public Whatsapp stored() {
            // The last one stays stored.
            return (stored.size() > 1 ? stored.remove() : stored.element()).get();
        }

        @Override
        public CompletableFuture<Whatsapp> resume(Whatsapp whatsapp) {
            resumed.add(whatsapp);
            return failure != null ? CompletableFuture.failedFuture(failure) : new CompletableFuture<>();
        }
    }

    /** An instance that keeps the binding's session on disk, as the one a real connection is made on does. */
    private static Whatsapp cobaltOnDisk(WhatsAppBinding binding) {
        var wa = Whatsapp.webBuilder().serializer(WhatsAppCobaltSession.serializer(binding.id))
                .newConnection(new WhatsAppCobaltSession(binding.id).sessionUuid())
                .unregistered(QrHandler.toPlainString(_ -> { }));
        // Cobalt writes a new instance's keys in the background, and its move takes a file already there away first: still
        // under way, it would do that to the keys a test writes next.
        AwaitFixture.await().until(() -> Files.exists(keysOf(binding)));
        return wa;
    }

    private static Path keysOf(WhatsAppBinding binding) {
        var session = new WhatsAppCobaltSession(binding.id);
        return session.sessionDir().resolve("web").resolve(session.sessionUuid().toString()).resolve("keys.proto");
    }

    private static void withCobalt(FakeCobalt cobalt, Runnable body) {
        WhatsAppCobaltSession.callWithConnectionForTest(cobalt, () -> {
            body.run();
            return null;
        });
    }

    private void set(String key, String value) {
        savedSettings.put(key, Play.configuration.getProperty(key));
        Play.configuration.setProperty(key, value);
    }

    /** A failed connect asks for its replacement on a thread of its own. */
    private void awaitWaits(int count) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(count, held.waits().size(), () -> "waits: " + held.waits()));
    }

    /** What is logged about the binding while {@code body} runs, whichever thread logs it. */
    private static List<String> messagesFor(WhatsAppBinding binding, Runnable body) {
        return EventLogger.captureMatchingForTest(
                        e -> (e.message() + " ").matches(".*\\bbinding " + binding.id + "\\b.*"), _ -> body.run())
                .stream().map(EventLogger.Captured::message).toList();
    }

    private static String storedPairedJid(WhatsAppBinding binding) {
        return Tx.run(() -> WhatsAppBinding.<WhatsAppBinding>findById(binding.id).pairedJid);
    }

    private WhatsAppBinding seedPairedBinding() {
        return seedBinding(PAIRED.toString());
    }

    private WhatsAppBinding seedBinding(String pairedJid) {
        var binding = Tx.run(() -> {
            var b = new WhatsAppBinding();
            b.agent = AgentService.create("jf45-" + UUID.randomUUID(), "openrouter", "gpt-4.1");
            b.transport = WhatsAppTransport.WHATSAPP_WEB;
            b.enabled = true;
            b.pairedJid = pairedJid;
            b.save();
            return b;
        });
        bindings.add(binding.id);
        return binding;
    }

    private static ChatMessageInfo info(String id, boolean fromMe) {
        var user = Jid.of("15551230000@s.whatsapp.net");
        var key = new ChatMessageKeyBuilder()
                .chatJid(user).senderJid(user).fromMe(fromMe).id(id).build();
        return new ChatMessageInfoBuilder()
                .key(key).senderJid(user)
                .message(MessageContainer.of(new TextMessageBuilder().text("hi").build()))
                .build();
    }
}
