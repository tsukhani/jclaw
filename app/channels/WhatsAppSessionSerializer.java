package channels;

import it.auties.whatsapp.api.ClientType;
import it.auties.whatsapp.controller.Controller;
import it.auties.whatsapp.controller.ControllerSerializer;
import it.auties.whatsapp.controller.Keys;
import it.auties.whatsapp.controller.Store;
import it.auties.whatsapp.model.mobile.PhoneNumber;

import java.nio.file.Path;
import java.util.LinkedList;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The serializer Cobalt writes one binding's session through: Cobalt's own protobuf serializer, until
 * {@link #stopWriting()}. A deleted binding needs that, because Cobalt writes a session again when WhatsApp answers
 * its close and from the JVM shutdown hook it adds for every connection, seconds to minutes after JClaw removed the
 * folder (JF-1265). So does a binding whose next connection starts from a new Cobalt instance, since the one left behind
 * may go on writing its old keys every 20 s.
 */
final class WhatsAppSessionSerializer implements ControllerSerializer {

    private final ControllerSerializer files;
    private final Runnable sessionDeleted;
    private final Set<CompletableFuture<Void>> writing = ConcurrentHashMap.newKeySet();
    private volatile boolean stopped;

    /** @param sessionDeleted run on Cobalt's thread once Cobalt has deleted the session, which it does only when WhatsApp
     *         unlinked the device, refused its login or banned the number */
    WhatsAppSessionSerializer(Path sessionDir, Runnable sessionDeleted) {
        this.files = ControllerSerializer.toProtobuf(sessionDir);
        this.sessionDeleted = sessionDeleted;
    }

    /** Drops every later write and delete; the result completes once the writes already under way have finished. */
    CompletableFuture<Void> stopWriting() {
        stopped = true;
        return CompletableFuture.allOf(writing.toArray(CompletableFuture[]::new));
    }

    @Override
    public CompletableFuture<Void> serializeKeys(Keys keys, boolean async) {
        return write(() -> files.serializeKeys(keys, async));
    }

    @Override
    public CompletableFuture<Void> serializeStore(Store store, boolean async) {
        return write(() -> files.serializeStore(store, async));
    }

    @Override
    public void linkMetadata(Controller<?> controller) {
        write(() -> {
            files.linkMetadata(controller);
            return CompletableFuture.completedFuture(null);
        });
    }

    // Registered before the stop check, so stopWriting() either sees this write or this write sees the stop.
    private CompletableFuture<Void> write(Supplier<CompletableFuture<Void>> write) {
        var finished = new CompletableFuture<Void>();
        writing.add(finished);
        finished.whenComplete((_, _) -> writing.remove(finished));
        if (stopped) {
            finished.complete(null);
            return finished;
        }
        try {
            var written = write.get();
            written.whenComplete((_, _) -> finished.complete(null));
            return written;
        } catch (RuntimeException e) {
            finished.complete(null);
            throw e;
        }
    }

    @Override
    public LinkedList<UUID> listIds(ClientType type) {
        return files.listIds(type);
    }

    @Override
    public LinkedList<PhoneNumber> listPhoneNumbers(ClientType type) {
        return files.listPhoneNumbers(type);
    }

    // newStoreKeysPair and deserializeStoreKeysPair stay Cobalt's defaults: they bind the Store and Keys to the
    // serializer they run on, and delegating them would bind the inner one, past stopWriting().

    @Override
    public Optional<Keys> deserializeKeys(ClientType type, UUID id) {
        return files.deserializeKeys(type, id);
    }

    @Override
    public Optional<Keys> deserializeKeys(ClientType type, PhoneNumber phoneNumber) {
        return files.deserializeKeys(type, phoneNumber);
    }

    @Override
    public Optional<Keys> deserializeKeys(ClientType type, String alias) {
        return files.deserializeKeys(type, alias);
    }

    @Override
    public Optional<Store> deserializeStore(ClientType type, UUID id) {
        return files.deserializeStore(type, id);
    }

    @Override
    public Optional<Store> deserializeStore(ClientType type, PhoneNumber phoneNumber) {
        return files.deserializeStore(type, phoneNumber);
    }

    @Override
    public Optional<Store> deserializeStore(ClientType type, String alias) {
        return files.deserializeStore(type, alias);
    }

    @Override
    public void deleteSession(Controller<?> controller) {
        // The folder may hold the session of the instance that took over.
        if (stopped) return;
        try {
            files.deleteSession(controller);
        } finally {
            sessionDeleted.run();
        }
    }

    @Override
    public CompletableFuture<Void> attributeStore(Store store) {
        return files.attributeStore(store);
    }
}
