import channels.WhatsAppCobaltRunner;
import channels.WhatsAppCobaltSession;
import channels.WhatsAppCobaltSession.Pairing;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import it.auties.whatsapp.api.DisconnectReason;
import it.auties.whatsapp.api.ErrorHandler;
import it.auties.whatsapp.api.OptionsBuilder;
import it.auties.whatsapp.api.WebOptionsBuilder;
import it.auties.whatsapp.api.Whatsapp;
import it.auties.whatsapp.model.jid.Jid;
import models.Agent;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.FunctionalTest;
import services.AtomicDirSwap;
import services.EventLogger;
import services.Tx;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * An unpaired WhatsApp-Web binding's pairing, with a stand-in for Cobalt's connection (JF-1265): the code the panel
 * gets, the empty folder every connection starts from, Cobalt's errors in the event log, the one reconnect when no code
 * comes within {@code %test.whatsapp.cobalt.pairingTimeoutMs} (300 ms), the panel's Pair again, and Cobalt's habit of
 * handing a later connection for the same session id the first one's instance, QR handler and listeners included. One
 * test reads the builder a real connection starts from, for the error handler it gives Cobalt (JF-1279).
 *
 * <p>Every code is sent synchronously inside the stand-in's connect, before the session starts its wait, so no test
 * races the 300 ms timeout.
 */
class WhatsAppPairingTimeoutTest extends FunctionalTest {

    private static final long TIMEOUT_MS = 300;
    private static final String NO_CODE = "WhatsApp sent no pairing code. Close this panel and pair again in a few "
            + "minutes; WhatsApp may be limiting new connections.";

    private static final Jid PAIRED = Jid.of("15551230000@s.whatsapp.net");

    private final List<Long> bindings = new ArrayList<>();
    private final List<Long> agents = new ArrayList<>();

    @BeforeEach
    void setup() {
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void teardown() throws IOException {
        WhatsAppCobaltRunner.stop();
        for (var id : bindings) {
            AtomicDirSwap.deleteRecursive(new WhatsAppCobaltSession(id).sessionDir());
            Tx.run(() -> {
                WhatsAppBinding b = WhatsAppBinding.findById(id);
                if (b != null) b.delete();
            });
        }
        for (var id : agents) {
            Tx.run(() -> {
                Agent a = Agent.findById(id);
                if (a != null) a.delete();
            });
        }
    }

    @Test
    void theCodeWhatsAppSendsReachesThePanelAsItsRawReference() {
        var cobalt = new FakeCobalt((n, c) -> c.pairing(n).qrHandler().accept("2@abc,def,ghi,1"));
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            throughoutTheTimeout(() -> {
                assertEquals(1, cobalt.connects());
                assertNull(text(qrStatus(binding), "problem"));
            });
        }));

        var status = qrStatus(binding);
        assertEquals("2@abc,def,ghi,1", text(status, "qr"));
        assertNull(text(status, "problem"));
        assertEquals(List.of(), warnings);
        assertEquals(1, cobalt.connects());
    }

    @Test
    void aLeftoverSessionIsGoneBeforeTheConnectionStarts() throws IOException {
        var cobalt = new FakeCobalt((n, c) -> c.pairing(n).qrHandler().accept("2@abc,def,ghi,1"));
        var binding = seedWebBinding();
        var folder = new WhatsAppCobaltSession(binding.id).sessionDir();
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("keys.proto"), "a session from November");

        withCobalt(cobalt, () -> WhatsAppCobaltRunner.register(binding));

        assertEquals(List.of(List.of()), cobalt.folderAtEachConnect);
    }

    @Test
    void noCodeInTheTimeoutReconnectsOnceFromAnEmptyFolder() {
        // Cobalt writes its keys as it connects; the reconnect must not find them. Its code ends the pairing, so no
        // give-up can land in the capture however late it closes.
        var cobalt = new FakeCobalt((n, c) -> {
            writeKeys(c.pairing(n));
            if (n == 2) c.pairing(2).qrHandler().accept("2@retry,def,ghi,1");
        });
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitConnects(cobalt, 2);
        }));

        assertEquals(List.of(firstWarning(binding)), warnings);
        assertEquals(List.of(List.of(), List.of()), cobalt.folderAtEachConnect);
    }

    @Test
    void noCodeAfterTheRetryTellsThePanelAndConnectsNoMore() {
        var cobalt = new FakeCobalt((_, _) -> { });
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitGiveUp(binding);
            throughoutTheTimeout(() -> {
                assertEquals(2, cobalt.connects());
                assertEquals(NO_CODE, text(qrStatus(binding), "problem"));
            });
        }));

        var status = qrStatus(binding);
        assertEquals(NO_CODE, text(status, "problem"));
        assertNull(text(status, "qr"));
        assertFalse(status.get("paired").getAsBoolean());
        assertEquals(List.of(firstWarning(binding), secondWarning(binding)), warnings);
        assertEquals(2, cobalt.connects());
    }

    @Test
    void aCodeOnTheRetryIsTheOneThePanelShows() {
        var cobalt = new FakeCobalt((n, c) -> {
            if (n == 2) c.pairing(2).qrHandler().accept("2@retry,def,ghi,1");
        });
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitConnects(cobalt, 2);
            throughoutTheTimeout(() -> {
                assertEquals(2, cobalt.connects());
                assertNull(text(qrStatus(binding), "problem"));
            });
        }));

        var status = qrStatus(binding);
        assertEquals("2@retry,def,ghi,1", text(status, "qr"));
        assertNull(text(status, "problem"));
        assertEquals(List.of(firstWarning(binding)), warnings);
        assertEquals(2, cobalt.connects());
    }

    @Test
    void aCodeTheReusedConnectionSendsThroughTheFirstHandlerCountsForTheRetry() {
        // Cobalt hands the retry the first attempt's instance, whose reconnect calls the first attempt's QR handler.
        var cobalt = new FakeCobalt((n, c) -> {
            if (n == 2) c.pairing(1).qrHandler().accept("2@reused,def,ghi,1");
        });
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitConnects(cobalt, 2);
            throughoutTheTimeout(() -> {
                assertEquals(2, cobalt.connects());
                assertNull(text(qrStatus(binding), "problem"));
            });
        }));

        var status = qrStatus(binding);
        assertEquals("2@reused,def,ghi,1", text(status, "qr"));
        assertNull(text(status, "problem"));
        assertEquals(List.of(firstWarning(binding)), warnings);
        assertEquals(2, cobalt.connects());
    }

    @Test
    void aReusedConnectionGetsItsListenersOnce() {
        var reused = CobaltSocket.unconnected();
        var listenersBeforeTheRetry = new CopyOnWriteArrayList<Integer>();
        var cobalt = new FakeCobalt(reused, (n, c) -> {
            if (n == 2) {
                listenersBeforeTheRetry.add(reused.store().listeners().size());
                c.pairing(1).qrHandler().accept("2@reused,def,ghi,1");
            }
        });
        var binding = seedWebBinding();
        int cobaltsOwn = reused.store().listeners().size();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitConnects(cobalt, 2);
        });

        assertEquals(List.of(cobaltsOwn + 3), listenersBeforeTheRetry);
        assertEquals(cobaltsOwn + 3, reused.store().listeners().size());
    }

    @Test
    void aLaterAttemptOnTheReusedConnectionReachesThePanel() {
        var cobalt = new FakeCobalt((n, c) -> {
            if (n == 3) c.pairing(1).qrHandler().accept("2@later,def,ghi,1");
        });
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitGiveUp(binding);
            assertTrue(pair(binding).get("started").getAsBoolean());
            throughoutTheTimeout(() -> {
                assertEquals(3, cobalt.connects());
                assertNull(text(qrStatus(binding), "problem"));
            });
        }));

        var status = qrStatus(binding);
        assertEquals("2@later,def,ghi,1", text(status, "qr"));
        assertNull(text(status, "problem"));
        assertEquals(List.of(firstWarning(binding), secondWarning(binding)), warnings);
        assertEquals(3, cobalt.connects());
    }

    @Test
    void pairingAgainAfterTheGiveUpStartsOneMoreAttemptAndClearsTheProblem() {
        var cobalt = new FakeCobalt((_, _) -> { });
        var binding = seedWebBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitGiveUp(binding);
            assertEquals(2, cobalt.connects());

            var started = pair(binding);

            assertEquals("{\"started\":true}", started.toString());
            assertEquals(3, cobalt.connects());
            assertNull(text(qrStatus(binding), "problem"));
        });
    }

    @Test
    void pairingAgainDuringALiveAttemptStartsNothing() {
        var cobalt = new FakeCobalt((n, c) -> c.pairing(n).qrHandler().accept("2@abc,def,ghi,1"));
        var binding = seedWebBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);

            var started = pair(binding);

            assertEquals("{\"started\":false}", started.toString());
            assertEquals(1, cobalt.connects());
            assertEquals("2@abc,def,ghi,1", text(qrStatus(binding), "qr"));
        });
    }

    @Test
    void aLoginThroughCobaltsOwnListenerPersistsThePairedJid() {
        var cobaltsOwn = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(cobaltsOwn, (n, c) -> c.pairing(n).qrHandler().accept("2@abc,def,ghi,1"));
        var binding = seedWebBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(cobaltsOwn, PAIRED);
        });

        assertEquals(PAIRED.toString(), storedPairedJid(binding));
    }

    @Test
    void aLoginThroughCobaltsOwnListenerAfterAGiveUpAndPairReachesTheNewSession() {
        var cobaltsOwn = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(cobaltsOwn, (_, _) -> { });
        var binding = seedWebBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitGiveUp(binding);
            assertTrue(pair(binding).get("started").getAsBoolean());
            CobaltSocket.logsIn(cobaltsOwn, PAIRED);
        });

        assertEquals(PAIRED.toString(), storedPairedJid(binding));
        assertEquals(3, cobalt.connects());
    }

    @Test
    void aLogOutThroughCobaltsOwnListenerClearsThePairedJid() {
        var cobaltsOwn = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(cobaltsOwn, (n, c) -> c.pairing(n).qrHandler().accept("2@abc,def,ghi,1"));
        var binding = seedWebBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.logsIn(cobaltsOwn, PAIRED);
            assertEquals(PAIRED.toString(), storedPairedJid(binding));

            for (var listener : cobaltsOwn.store().listeners()) {
                listener.onDisconnected(cobaltsOwn, DisconnectReason.LOGGED_OUT);
                listener.onDisconnected(DisconnectReason.LOGGED_OUT);
            }

            AwaitFixture.await().untilAsserted(() -> assertNull(storedPairedJid(binding)));
        });
    }

    @Test
    void aLoginTakesTheCodeOffThePanelForGood() {
        var cobaltsOwn = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(cobaltsOwn, (n, c) -> c.pairing(n).qrHandler().accept("2@abc,def,ghi,1"));
        var binding = seedWebBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.opens(cobaltsOwn);
            assertEquals("2@abc,def,ghi,1", text(qrStatus(binding), "qr"));

            CobaltSocket.logsIn(cobaltsOwn, PAIRED);
            CobaltSocket.isClosedByCobalt(cobaltsOwn);
            assertNull(text(qrStatus(binding), "qr"));

            // Back up, and not logged in yet.
            CobaltSocket.opens(cobaltsOwn);
            assertNull(WhatsAppCobaltRunner.pendingQr(binding.id));
        });
    }

    @Test
    void aCodeWhoseConnectionIsDownIsNotShown() {
        var cobaltsOwn = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(cobaltsOwn, (n, c) -> c.pairing(n).qrHandler().accept("2@abc,def,ghi,1"));
        var binding = seedWebBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            CobaltSocket.opens(cobaltsOwn);
            assertEquals("2@abc,def,ghi,1", text(qrStatus(binding), "qr"));

            CobaltSocket.isClosedByWhatsApp(cobaltsOwn);

            var status = qrStatus(binding);
            assertNull(text(status, "qr"));
            assertFalse(status.get("paired").getAsBoolean());
        });
    }

    @Test
    void aCodeNobodyScansEndsThePairingAndPairStartsANewOne() {
        var held = new HeldBotRetries();
        var cobaltsOwn = CobaltSocket.unconnected();
        var cobalt = new FakeCobalt(cobaltsOwn, (n, c) -> c.pairing(n).qrHandler().accept("2@code" + n + ",def,ghi,1"));
        var binding = seedWebBinding();

        held.hold();
        try {
            withCobalt(cobalt, () -> {
                WhatsAppCobaltRunner.register(binding);
                CobaltSocket.opens(cobaltsOwn);
                CobaltSocket.isClosedByWhatsApp(cobaltsOwn);
                held.fire();
                assertNull(text(qrStatus(binding), "problem"));
                held.fire();

                var status = qrStatus(binding);
                assertEquals("The pairing code is no longer valid. Close this panel and pair again.",
                        text(status, "problem"));
                assertNull(text(status, "qr"));
                assertEquals(2, held.waits().size(), "a pairing nobody watches was started again");
                assertEquals(1, cobalt.connects());

                assertEquals("{\"started\":true}", pair(binding).toString());
                CobaltSocket.opens(cobaltsOwn);
                status = qrStatus(binding);
                assertEquals("2@code2,def,ghi,1", text(status, "qr"));
                assertNull(text(status, "problem"));
            });
        } finally {
            held.release();
        }
    }

    @Test
    void disablingTheBindingDuringItsWaitEndsThePairing() {
        assertEndsThePairing(binding -> assertIsOk(PUT("/api/channels/whatsapp/bindings/" + binding.id,
                "application/json", "{\"enabled\": false}")));
    }

    @Test
    void deletingTheBindingDuringItsWaitEndsThePairing() {
        assertEndsThePairing(binding -> assertIsOk(DELETE("/api/channels/whatsapp/bindings/" + binding.id)));
    }

    /** {@code close}, run inside a 1 s wait, leaves the silent pairing with no retry and no give-up. */
    private void assertEndsThePairing(Consumer<WhatsAppBinding> close) {
        var cobalt = new FakeCobalt((_, _) -> { });
        var binding = seedWebBinding();
        var saved = Play.configuration.getProperty(WhatsAppCobaltSession.PAIRING_TIMEOUT_PROPERTY);
        Play.configuration.setProperty(WhatsAppCobaltSession.PAIRING_TIMEOUT_PROPERTY, "1000");
        try {
            var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
                WhatsAppCobaltRunner.register(binding);
                close.accept(binding);
                throughout(Duration.ofMillis(2500), () -> assertEquals(1, cobalt.connects()));
            }));

            assertEquals(1, cobalt.connects());
            assertEquals(List.of(), warnings.stream().filter(w -> w.contains("no pairing code")).toList());
        } finally {
            if (saved == null) Play.configuration.remove(WhatsAppCobaltSession.PAIRING_TIMEOUT_PROPERTY);
            else Play.configuration.setProperty(WhatsAppCobaltSession.PAIRING_TIMEOUT_PROPERTY, saved);
        }
    }

    @Test
    void aConnectThatFailsStillReachesTheRetryAndTheGiveUp() {
        var cobalt = new FakeCobalt((n, _) -> {
            if (n == 1) throw new IllegalStateException("down");
        });
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitGiveUp(binding);
        }));

        assertEquals(List.of(firstWarning(binding), secondWarning(binding)), warnings);
        assertEquals(2, cobalt.connects());
    }

    @Test
    void pairingAgainRestartsAPairedBindingWhosePairingGaveUp() {
        var cobalt = new FakeCobalt((_, _) -> { });
        var binding = seedWebBinding(PAIRED.toString());

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitGiveUp(binding);

            assertEquals("{\"started\":true}", pair(binding).toString());
            assertEquals(3, cobalt.connects());
        });
    }

    @Test
    void disablingABindingWhosePairingGaveUpDropsItsProblem() {
        var cobalt = new FakeCobalt((_, _) -> { });
        var binding = seedWebBinding();

        withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            awaitGiveUp(binding);

            assertIsOk(PUT("/api/channels/whatsapp/bindings/" + binding.id, "application/json", "{\"enabled\": false}"));

            assertNull(text(qrStatus(binding), "problem"));
        });
    }

    @Test
    void aRetryAfterTheStandInsCallHasReturnedConnectsNowhere() {
        var cobalt = new FakeCobalt((_, _) -> { });
        var binding = seedWebBinding();

        var logged = EventLogger.captureMatchingForTest(
                e -> (e.message() + " ").contains("binding " + binding.id + " "),
                seen -> {
                    withCobalt(cobalt, () -> WhatsAppCobaltRunner.register(binding));
                    AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertTrue(
                            seen.stream().anyMatch(e -> e.message().contains("skipped in test mode")),
                            "the retry never reached the stand-in's end: " + seen));
                });

        assertEquals(1, cobalt.connects());
        assertEquals(List.of("WhatsApp-Web pairing started for binding " + binding.id,
                        "WhatsApp-Web connection for binding " + binding.id + " skipped in test mode"),
                logged.stream().map(EventLogger.Captured::message)
                        .filter(m -> m.contains("pairing started") || m.contains("skipped in test mode")).toList());
    }

    @Test
    void aLoginBeforeTheTimeoutNeedsNoReconnect() {
        var cobalt = new FakeCobalt((n, c) -> c.pairing(n).loggedIn().accept(Jid.of("15551230000@s.whatsapp.net")));
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> withCobalt(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            throughoutTheTimeout(() -> assertEquals(1, cobalt.connects()));
        }));

        assertEquals(List.of(), warnings);
        assertEquals(1, cobalt.connects());
        assertEquals("15551230000@s.whatsapp.net", storedPairedJid(binding));
    }

    @Test
    void cobaltsErrorsReachTheEventLogAndCobaltStillDecides() {
        var cobaltsOwn = CobaltSocket.unconnected();
        var results = new CopyOnWriteArrayList<ErrorHandler.Result>();
        var cobalt = new FakeCobalt((n, c) -> {
            c.pairing(n).qrHandler().accept("2@abc,def,ghi,1");
            results.add(c.pairing(n).errorHandler().handleError(cobaltsOwn, ErrorHandler.Location.LOGIN,
                    new IllegalStateException("boom")));
        });
        var binding = seedWebBinding();

        var logged = EventLogger.captureMatchingForTest(e -> e.message().contains("binding " + binding.id + " "),
                _ -> withCobalt(cobalt, () -> WhatsAppCobaltRunner.register(binding)));

        var errors = logged.stream().filter(e -> !"INFO".equals(e.level()))
                .map(e -> e.level() + " " + e.message()).toList();
        assertEquals(List.of("WARN WhatsApp-Web error for binding " + binding.id + " at LOGIN: boom"), errors);
        var cobaltsChoice = ErrorHandler.toTerminal().handleError(cobaltsOwn, ErrorHandler.Location.LOGIN,
                new IllegalStateException("boom"));
        assertEquals(List.of(cobaltsChoice), results);
    }

    @Test
    void theBuilderOfARealConnectionGivesCobaltTheHandlerThatLogsItsErrors() throws ReflectiveOperationException {
        var cobaltsOwn = CobaltSocket.unconnected();
        var boom = new IllegalStateException("boom");
        var results = new ArrayList<ErrorHandler.Result>();
        var binding = seedWebBinding();
        try {
            var handler = handlerIn(new WhatsAppCobaltSession(binding.id).builderForTest(binding));
            assertNotNull(handler, "the builder gave Cobalt no error handler");

            var logged = EventLogger.captureForTest(
                    () -> results.add(handler.handleError(cobaltsOwn, ErrorHandler.Location.LOGIN, boom)));

            assertEquals(List.of(new EventLogger.Captured("WARN", "channel", binding.agent.name, "whatsapp",
                    "WhatsApp-Web error for binding " + binding.id + " at LOGIN: boom", null)), logged);
            assertEquals(List.of(ErrorHandler.toTerminal().handleError(cobaltsOwn, ErrorHandler.Location.LOGIN, boom)),
                    results);
        } finally {
            // Waits for the keys Cobalt writes off this thread as the builder is made, then removes their folder.
            WhatsAppCobaltRunner.deleted(binding.id);
        }
    }

    // --- helpers ---

    /** Read from the builder's own field, as Cobalt 0.0.10 has no accessor for it. */
    private static ErrorHandler handlerIn(WebOptionsBuilder builder) throws ReflectiveOperationException {
        var field = OptionsBuilder.class.getDeclaredField("errorHandler");
        field.setAccessible(true);
        return (ErrorHandler) field.get(builder);
    }

    /**
     * Stands in for Cobalt: records the session folder's files as each connection starts, runs the script with the
     * attempt's number, and hands back {@code instance}, the same one every time, as Cobalt does for one session id.
     */
    private static final class FakeCobalt implements WhatsAppCobaltSession.ConnectionForTest {
        final List<List<String>> folderAtEachConnect = new CopyOnWriteArrayList<>();
        private final List<Pairing> pairings = new CopyOnWriteArrayList<>();
        private final Whatsapp instance;
        private final BiConsumer<Integer, FakeCobalt> script;

        FakeCobalt(BiConsumer<Integer, FakeCobalt> script) {
            this(null, script);
        }

        FakeCobalt(Whatsapp instance, BiConsumer<Integer, FakeCobalt> script) {
            this.instance = instance;
            this.script = script;
        }

        @Override
        public Whatsapp connect(Pairing pairing) {
            folderAtEachConnect.add(listing(pairing.sessionDir()));
            pairings.add(pairing);
            script.accept(pairings.size(), this);
            return instance;
        }

        /** What attempt {@code n} (from 1) was given. */
        Pairing pairing(int n) {
            return pairings.get(n - 1);
        }

        int connects() {
            return pairings.size();
        }
    }

    private WhatsAppBinding seedWebBinding() {
        return seedWebBinding(null);
    }

    private WhatsAppBinding seedWebBinding(String pairedJid) {
        var binding = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf1265-" + UUID.randomUUID();
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var b = new WhatsAppBinding();
            b.agent = agent;
            b.transport = WhatsAppTransport.WHATSAPP_WEB;
            b.enabled = true;
            b.pairedJid = pairedJid;
            b.save();
            return b;
        });
        bindings.add(binding.id);
        agents.add(binding.agent.id);
        return binding;
    }

    private static String storedPairedJid(WhatsAppBinding binding) {
        return Tx.run(() -> WhatsAppBinding.<WhatsAppBinding>findById(binding.id).pairedJid);
    }

    private static void withCobalt(FakeCobalt cobalt, Runnable body) {
        WhatsAppCobaltSession.callWithConnectionForTest(cobalt, () -> {
            body.run();
            return null;
        });
    }

    private static String firstWarning(WhatsAppBinding binding) {
        return "WhatsApp sent no pairing code for binding " + binding.id + " in 300 ms; reconnecting once";
    }

    private static String secondWarning(WhatsAppBinding binding) {
        return "WhatsApp sent no pairing code for binding " + binding.id + " after a retry";
    }

    /** The WARN lines naming the binding while {@code body} runs, whichever thread logs them. */
    private static List<String> warningsFor(WhatsAppBinding binding, Runnable body) {
        return EventLogger.captureMatchingForTest(
                        e -> "WARN".equals(e.level()) && (e.message() + " ").contains("binding " + binding.id + " "),
                        _ -> body.run())
                .stream().map(EventLogger.Captured::message).toList();
    }

    private JsonObject qrStatus(WhatsAppBinding binding) {
        var response = GET("/api/channels/whatsapp/bindings/" + binding.id + "/qr");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private JsonObject pair(WhatsAppBinding binding) {
        var response = POST("/api/channels/whatsapp/bindings/" + binding.id + "/pair", "application/json", "{}");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    /** A field of the QR status, or null when it is absent or null. */
    private static String text(JsonObject status, String field) {
        var value = status.get(field);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static void writeKeys(Pairing pairing) {
        try {
            Files.createDirectories(pairing.sessionDir());
            Files.writeString(pairing.sessionDir().resolve("keys.proto"), "keys");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> listing(Path folder) {
        if (!Files.isDirectory(folder)) return List.of();
        try (var files = Files.list(folder)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitConnects(FakeCobalt cobalt, int connects) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(connects, cobalt.connects()));
    }

    /** Until the panel shows the give-up, which ends a pairing whose retry got no code either. */
    private void awaitGiveUp(WhatsAppBinding binding) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertEquals(NO_CODE, text(qrStatus(binding), "problem")));
    }

    /** {@link #throughout} three pairing timeouts, long enough for one to fire. */
    private static void throughoutTheTimeout(ThrowingRunnable invariant) {
        throughout(Duration.ofMillis(3 * TIMEOUT_MS), invariant);
    }

    /** Waits out {@code window}, with {@code invariant} holding at each check in it. */
    private static void throughout(Duration window, ThrowingRunnable invariant) {
        AwaitFixture.await().pollInterval(Duration.ofMillis(50)).during(window).atMost(window.plusSeconds(5))
                .untilAsserted(invariant);
    }
}
