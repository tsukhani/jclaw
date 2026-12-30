import it.auties.whatsapp.api.DisconnectReason;
import it.auties.whatsapp.api.QrHandler;
import it.auties.whatsapp.api.Whatsapp;
import it.auties.whatsapp.controller.ControllerSerializer;
import it.auties.whatsapp.model.jid.Jid;
import it.auties.whatsapp.socket.SocketHandler;
import it.auties.whatsapp.socket.SocketState;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Takes a real Cobalt instance through what WhatsApp does to its connection, with no connection open: the state is set
 * in the private field Cobalt 0.0.10 keeps it in, and what follows, listeners and stored session included, is Cobalt's
 * own code.
 */
final class CobaltSocket {

    private CobaltSocket() {}

    /** An instance that is never connected and writes nothing. */
    static Whatsapp unconnected() {
        return Whatsapp.webBuilder().serializer(ControllerSerializer.discarding())
                .newConnection(UUID.randomUUID()).unregistered(QrHandler.toPlainString(_ -> { }));
    }

    /** The handshake is done. */
    static void opens(Whatsapp wa) {
        state(wa).set(SocketState.CONNECTED);
    }

    /** The connection stops in the middle of its handshake. */
    static void sticksInItsHandshake(Whatsapp wa) {
        state(wa).set(SocketState.HANDSHAKING);
    }

    static void logsIn(Whatsapp wa, Jid as) {
        opens(wa);
        wa.store().setJid(as);
        for (var listener : wa.store().listeners()) {
            listener.onLoggedIn(wa);
            listener.onLoggedIn();
        }
    }

    /** WhatsApp closes an open connection first: Cobalt tells no listener. */
    static void isClosedByWhatsApp(Whatsapp wa) {
        handler(wa).onClose();
    }

    /** Cobalt closes the connection itself, as after a crypto failure, and WhatsApp answers the close: Cobalt tells its listeners. */
    static void isClosedByCobalt(Whatsapp wa) {
        handler(wa).disconnect(DisconnectReason.DISCONNECTED).join();
        handler(wa).onClose();
    }

    /** WhatsApp says the device is unlinked, or refuses its login: Cobalt deletes the stored session, then closes. */
    static void isUnlinked(Whatsapp wa) {
        handler(wa).disconnect(DisconnectReason.LOGGED_OUT).join();
        handler(wa).onClose();
    }

    /** What Cobalt's connect does once the socket is open: every later builder for the session id gets this instance. */
    static void isKeptByCobalt(Whatsapp wa) {
        instances().put(wa.store().uuid(), wa);
    }

    private static SocketHandler handler(Whatsapp wa) {
        return (SocketHandler) field(Whatsapp.class, "socketHandler", wa);
    }

    @SuppressWarnings("unchecked")
    private static AtomicReference<SocketState> state(Whatsapp wa) {
        return (AtomicReference<SocketState>) field(SocketHandler.class, "state", handler(wa));
    }

    @SuppressWarnings("unchecked")
    private static Map<UUID, Whatsapp> instances() {
        return (Map<UUID, Whatsapp>) field(Whatsapp.class, "instances", null);
    }

    private static Object field(Class<?> owner, String name, Object of) {
        try {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(of);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
