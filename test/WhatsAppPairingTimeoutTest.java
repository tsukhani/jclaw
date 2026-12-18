import channels.WhatsAppCobaltRunner;
import channels.WhatsAppCobaltSession;
import channels.WhatsAppCobaltSession.Pairing;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import it.auties.whatsapp.api.ErrorHandler;
import it.auties.whatsapp.api.QrHandler;
import it.auties.whatsapp.api.Whatsapp;
import it.auties.whatsapp.controller.ControllerSerializer;
import it.auties.whatsapp.model.jid.Jid;
import models.Agent;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.FunctionalTest;
import services.AtomicDirSwap;
import services.EventLogger;
import services.Tx;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * An unpaired WhatsApp-Web binding's pairing, with a stand-in for Cobalt's connection (JF-1265): the code the panel
 * gets, the empty folder every connection starts from, Cobalt's errors in the event log, and the one reconnect when
 * no code comes within {@code %test.whatsapp.cobalt.pairingTimeoutMs} (300 ms).
 */
class WhatsAppPairingTimeoutTest extends FunctionalTest {

    private static final long TIMEOUT_MS = 300;
    private static final String NO_CODE = "WhatsApp sent no pairing code. Close this panel and pair again in a few "
            + "minutes; WhatsApp may be limiting new connections.";

    private final List<Long> bindings = new ArrayList<>();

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
                if (b != null) {
                    var agent = b.agent;
                    b.delete();
                    if (agent != null) agent.delete();
                }
            });
        }
    }

    @Test
    void theCodeWhatsAppSendsReachesThePanelAsItsRawReference() {
        var cobalt = new FakeCobalt((_, pairing) -> emitLater(pairing, "2@abc,def,ghi,1"));
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> {
            register(binding, cobalt);
            awaitTrue(() -> text(qrStatus(binding), "qr") != null);
            idle(3 * TIMEOUT_MS);
        });

        var status = qrStatus(binding);
        assertEquals("2@abc,def,ghi,1", text(status, "qr"));
        assertNull(text(status, "problem"));
        assertEquals(List.of(), warnings);
        assertEquals(1, cobalt.connects());
    }

    @Test
    void aLeftoverSessionIsGoneBeforeTheConnectionStarts() throws IOException {
        var cobalt = new FakeCobalt((_, pairing) -> pairing.qrHandler().accept("2@abc,def,ghi,1"));
        var binding = seedWebBinding();
        var folder = new WhatsAppCobaltSession(binding.id).sessionDir();
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("keys.proto"), "a session from November");

        register(binding, cobalt);

        assertEquals(List.of(List.of()), cobalt.folderAtEachConnect);
    }

    @Test
    void noCodeInTheTimeoutReconnectsOnceFromAnEmptyFolder() {
        // Cobalt writes its keys as it connects; the reconnect must not find them.
        var cobalt = new FakeCobalt((_, pairing) -> writeKeys(pairing));
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> {
            register(binding, cobalt);
            awaitTrue(() -> cobalt.connects() == 2);
        });

        assertEquals(List.of("WhatsApp sent no pairing code for binding " + binding.id
                + " in 300 ms; reconnecting once from a fresh session"), warnings);
        assertEquals(List.of(List.of(), List.of()), cobalt.folderAtEachConnect);
    }

    @Test
    void noCodeAfterTheRetryTellsThePanelAndConnectsNoMore() {
        var cobalt = new FakeCobalt((_, _) -> { });
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> {
            register(binding, cobalt);
            awaitTrue(() -> text(qrStatus(binding), "problem") != null);
            idle(3 * TIMEOUT_MS);
        });

        var status = qrStatus(binding);
        assertEquals(NO_CODE, text(status, "problem"));
        assertNull(text(status, "qr"));
        assertFalse(status.get("paired").getAsBoolean());
        assertEquals(List.of(
                "WhatsApp sent no pairing code for binding " + binding.id
                        + " in 300 ms; reconnecting once from a fresh session",
                "WhatsApp sent no pairing code for binding " + binding.id + " after a retry"), warnings);
        assertEquals(2, cobalt.connects());
    }

    @Test
    void aCodeOnTheRetryIsTheOneThePanelShows() {
        var cobalt = new FakeCobalt((attempt, pairing) -> {
            if (attempt == 2) emitLater(pairing, "2@retry,def,ghi,1");
        });
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> {
            register(binding, cobalt);
            awaitTrue(() -> text(qrStatus(binding), "qr") != null);
            idle(3 * TIMEOUT_MS);
        });

        var status = qrStatus(binding);
        assertEquals("2@retry,def,ghi,1", text(status, "qr"));
        assertNull(text(status, "problem"));
        assertEquals(List.of("WhatsApp sent no pairing code for binding " + binding.id
                + " in 300 ms; reconnecting once from a fresh session"), warnings);
        assertEquals(2, cobalt.connects());
    }

    @Test
    void aLoginBeforeTheTimeoutNeedsNoReconnect() {
        var cobalt = new FakeCobalt((_, pairing) -> pairing.loggedIn().accept(Jid.of("15551230000@s.whatsapp.net")));
        var binding = seedWebBinding();

        var warnings = warningsFor(binding, () -> {
            register(binding, cobalt);
            idle(3 * TIMEOUT_MS);
        });

        assertEquals(List.of(), warnings);
        assertEquals(1, cobalt.connects());
        assertEquals("15551230000@s.whatsapp.net",
                Tx.run(() -> WhatsAppBinding.<WhatsAppBinding>findById(binding.id).pairedJid));
    }

    @Test
    void cobaltsErrorsReachTheEventLogAndCobaltStillDecides() {
        var cobaltsOwn = Whatsapp.webBuilder().serializer(ControllerSerializer.discarding())
                .newConnection(UUID.randomUUID()).unregistered(QrHandler.toPlainString(_ -> { }));
        var results = new CopyOnWriteArrayList<ErrorHandler.Result>();
        var cobalt = new FakeCobalt((_, pairing) -> {
            pairing.qrHandler().accept("2@abc,def,ghi,1");
            results.add(pairing.errorHandler().handleError(cobaltsOwn, ErrorHandler.Location.LOGIN,
                    new IllegalStateException("boom")));
        });
        var binding = seedWebBinding();

        var logged = EventLogger.captureMatchingForTest(e -> e.message().contains("binding " + binding.id + " "),
                _ -> register(binding, cobalt));

        var errors = logged.stream().filter(e -> !"INFO".equals(e.level()))
                .map(e -> e.level() + " " + e.message()).toList();
        assertEquals(List.of("WARN WhatsApp-Web error for binding " + binding.id + " at LOGIN: boom"), errors);
        var cobaltsChoice = ErrorHandler.toTerminal().handleError(cobaltsOwn, ErrorHandler.Location.LOGIN,
                new IllegalStateException("boom"));
        assertEquals(List.of(cobaltsChoice), results);
    }

    // --- helpers ---

    /** Stands in for Cobalt: records the session folder's files as each connection starts, then runs the script. */
    private static final class FakeCobalt implements WhatsAppCobaltSession.ConnectionForTest {
        final List<List<String>> folderAtEachConnect = new CopyOnWriteArrayList<>();
        private final BiConsumer<Integer, Pairing> script;

        FakeCobalt(BiConsumer<Integer, Pairing> script) {
            this.script = script;
        }

        @Override
        public void connect(Pairing pairing) {
            folderAtEachConnect.add(listing(pairing.sessionDir()));
            script.accept(folderAtEachConnect.size(), pairing);
        }

        int connects() {
            return folderAtEachConnect.size();
        }
    }

    private WhatsAppBinding seedWebBinding() {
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
            b.save();
            return b;
        });
        bindings.add(binding.id);
        return binding;
    }

    private static void register(WhatsAppBinding binding, FakeCobalt cobalt) {
        WhatsAppCobaltSession.callWithConnectionForTest(cobalt, () -> {
            WhatsAppCobaltRunner.register(binding);
            return null;
        });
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

    /** A field of the QR status, or null when it is absent or null. */
    private static String text(JsonObject status, String field) {
        var value = status.get(field);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static void emitLater(Pairing pairing, String code) {
        Thread.ofVirtual().start(() -> {
            idle(50);
            pairing.qrHandler().accept(code);
        });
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

    private static void awaitTrue(BooleanSupplier condition) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "the condition never held within 10 s");
            idle(25);
        }
    }

    private static void idle(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
