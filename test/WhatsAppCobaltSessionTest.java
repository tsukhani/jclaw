import channels.WhatsAppCobaltRunner;
import channels.WhatsAppCobaltSession;
import it.auties.whatsapp.model.info.ChatMessageInfo;
import it.auties.whatsapp.model.info.ChatMessageInfoBuilder;
import it.auties.whatsapp.model.jid.Jid;
import it.auties.whatsapp.model.message.model.ChatMessageKeyBuilder;
import it.auties.whatsapp.model.message.model.MessageContainer;
import it.auties.whatsapp.model.message.standard.TextMessageBuilder;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.EventLogger;
import utils.TestJvm;

import java.nio.file.Files;
import java.util.List;

/**
 * Unit coverage for the side-effect-free seams of the Cobalt session + runner (JCLAW-448/449), and for the test mode
 * that keeps every session from reaching WhatsApp (JF-1265). {@code WhatsAppPairingTimeoutTest} drives a pairing.
 */
class WhatsAppCobaltSessionTest extends UnitTest {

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
        assertEquals(Long.valueOf(99L), session.bindingId());
    }

    @Test
    void runnerLookupsForUnknownBindingAreEmpty() {
        // Read-only lookups against a binding the runner has never opened: must be
        // null/false without mutating the global registry.
        long unknown = -987654321L;
        assertNull(WhatsAppCobaltRunner.pendingQr(unknown));
        assertNull(WhatsAppCobaltRunner.session(unknown));
        assertFalse(WhatsAppCobaltRunner.isPaired(unknown));
        // null binding id resolves to null defensively.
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

    /** Build a minimal text ChatMessageInfo with the given id + fromMe flag. */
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
