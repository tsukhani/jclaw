package services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import utils.AppClock;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * What a hand-off that stops this JVM records before it does (JF-351): a restart, an upgrade, or a database restore,
 * repair or compaction, which the boot that follows delivers as a "JClaw is back" notice, marking each destination
 * once its own send succeeded. A file beside
 * {@code logs/restart-status.json}, not a table: a restore replaces the database with this JVM down, so a row
 * written before the stop would be gone when the next boot looks for it.
 */
public final class SystemEvents {

    private static final String CATEGORY = "restart";

    /** Delivered events kept for diagnosis; an undelivered one is never dropped for this. */
    static final int KEPT = 20;

    static final String FILE = "logs/system-events.json";

    public enum Kind {
        RESTART, UPGRADE, RESTORE, REPAIR, COMPACT;

        /** The {@code jclaw.sh} subcommand the hand-off runs. */
        public String subcommand() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static @Nullable Kind forSubcommand(String subcommand) {
            return Arrays.stream(values()).filter(kind -> kind.subcommand().equals(subcommand)).findFirst().orElse(null);
        }
    }

    /**
     * @param agent          the agent whose turn asked, by name; null when the operator asked
     * @param conversationId the conversation whose turn asked; null when no turn did
     * @param detail         what it acts on: a restore's backup, an upgrade's target version; null for none
     * @param stoppedAt      when the JVM that recorded it stopped, stamped by its shutdown; null after a hard stop
     * @param claimedBy      the start time, in epoch ms, of the JVM delivering it; null until a boot takes it
     * @param deliveredTo    the destinations whose send succeeded, which a boot that takes it again skips
     * @param supersededBy   the newer event told in its place; null unless one was
     * @param deliveredAt    when its delivery ended: each destination told or given up, or nobody to be told; null
     *                       while a boot may still deliver it
     */
    public record SystemEvent(String id, Kind kind, Instant occurredAt, @Nullable String agent,
                              @Nullable Long conversationId, @Nullable String detail, @Nullable Instant stoppedAt,
                              @Nullable Long claimedBy, List<String> deliveredTo, @Nullable String supersededBy,
                              @Nullable Instant deliveredAt) {

        public SystemEvent {
            deliveredTo = List.copyOf(deliveredTo);
        }

        /** Who asked, as a notice names them. */
        public String requester() {
            return agent == null ? "the operator" : "agent " + agent;
        }

        /** When JClaw went down for it: the recording JVM's stop, else the hand-off itself. */
        public Instant wentDownAt() {
            return stoppedAt != null ? stoppedAt : occurredAt;
        }

        SystemEvent withStoppedAt(Instant at) {
            return new SystemEvent(id, kind, occurredAt, agent, conversationId, detail, at, claimedBy, deliveredTo,
                    supersededBy, deliveredAt);
        }

        SystemEvent withClaimedBy(long claimant) {
            return new SystemEvent(id, kind, occurredAt, agent, conversationId, detail, stoppedAt, claimant,
                    deliveredTo, supersededBy, deliveredAt);
        }

        SystemEvent withDeliveredTo(String destination) {
            if (deliveredTo.contains(destination)) return this;
            var told = new ArrayList<>(deliveredTo);
            told.add(destination);
            return new SystemEvent(id, kind, occurredAt, agent, conversationId, detail, stoppedAt, claimedBy, told,
                    supersededBy, deliveredAt);
        }

        SystemEvent withDeliveredAt(Instant at, @Nullable String newer) {
            return new SystemEvent(id, kind, occurredAt, agent, conversationId, detail, stoppedAt, claimedBy,
                    deliveredTo, newer, at);
        }
    }

    private SystemEvents() {}

    /** {@link #FILE}; each test JVM, which shares the checkout, keeps its own. */
    public static Path file() {
        return RestartService.restartFile("system-events.json");
    }

    /**
     * Records a hand-off about to stop this JVM. Best effort: a hand-off is never refused for the notice's sake.
     *
     * @return the event recorded, or null when it could not be written
     */
    public static synchronized @Nullable SystemEvent record(Kind kind, @Nullable String agent,
                                                          @Nullable Long conversationId, @Nullable String detail) {
        var event = new SystemEvent(UUID.randomUUID().toString(), kind, AppClock.now(), agent, conversationId, detail,
                null, null, List.of(), null, null);
        try {
            // An unreadable file is replaced: its events could not be delivered anyway.
            var events = new ArrayList<>(readOrEmpty());
            events.add(event);
            write(pruned(events));
            return event;
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(CATEGORY, "The %s could not be recorded, so nobody will be told JClaw is back"
                    .formatted(kind.subcommand()), e.toString());
            return null;
        }
    }

    /** Drops an event whose hand-off failed: JClaw stays up, so no boot should report it. */
    public static synchronized void forget(String id) {
        update(events -> events.stream().filter(e -> !e.id().equals(id)).toList(),
                "A failed hand-off's event could not be removed");
    }

    /** The newest hand-off this run recorded, so the one stopping JClaw now; null when none did. */
    public static synchronized @Nullable SystemEvent handedOff() {
        var runStarted = runStarted();
        return readOrEmpty().stream().filter(e -> isOpenSince(e, runStarted)).reduce((_, newer) -> newer).orElse(null);
    }

    /** {@link #markStopped} for the run stopping now: {@code jobs.ShutdownJob} calls it, so it touches no database. */
    public static void markStopping() {
        markStopped(AppClock.now(), runStarted());
    }

    private static Instant runStarted() {
        return Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime());
    }

    /** Whether the run that started at {@code runStarted} recorded it, and nothing has stamped, taken or ended it. */
    private static boolean isOpenSince(SystemEvent e, Instant runStarted) {
        return e.stoppedAt() == null && e.claimedBy() == null && e.deliveredAt() == null
                && !e.occurredAt().isBefore(runStarted);
    }

    /** Stamps {@code at} as when JClaw went down on each event the run that started at {@code runStarted} recorded. */
    public static synchronized void markStopped(Instant at, Instant runStarted) {
        update(events -> events.stream()
                        .map(e -> isOpenSince(e, runStarted) ? e.withStoppedAt(at) : e)
                        .toList(),
                "The time JClaw stopped could not be recorded on its pending notice");
    }

    /**
     * Takes, for the JVM that started at {@code claimant}, every undelivered event from before {@code before} that it
     * has not taken already: a dev-mode reload re-runs the boot jobs in the same JVM, while a JVM that took an event
     * and died before delivering it, as an upgrade rolled back does, leaves it to the next. Empty when the claim
     * cannot be written, since an event delivered and never marked would be delivered at every boot.
     */
    public static synchronized List<SystemEvent> claim(Instant before, long claimant) {
        List<SystemEvent> events;
        try {
            events = read();
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(CATEGORY, "The record of JClaw's last restart could not be read, so nobody is told JClaw "
                    + "is back", e.toString());
            discardUnreadable();
            return List.of();
        }
        var taken = events.stream()
                .filter(e -> e.deliveredAt() == null && e.occurredAt().isBefore(before)
                        && !Objects.equals(e.claimedBy(), claimant))
                .map(e -> e.withClaimedBy(claimant))
                .toList();
        if (taken.isEmpty()) return List.of();
        var ids = taken.stream().map(SystemEvent::id).toList();
        try {
            write(events.stream().map(e -> ids.contains(e.id()) ? e.withClaimedBy(claimant) : e).toList());
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(CATEGORY, "The record of JClaw's last restart could not be updated, so nobody is told "
                    + "JClaw is back", e.toString());
            return List.of();
        }
        return taken;
    }

    /** The event as the file holds it now, while its delivery has not ended; null once it has, or when unreadable. */
    public static synchronized @Nullable SystemEvent pending(String id) {
        return readOrEmpty().stream().filter(e -> e.id().equals(id) && e.deliveredAt() == null).findFirst()
                .orElse(null);
    }

    /**
     * Marks one destination told, once its send succeeded: a boot that takes the event again, after this one died
     * delivering it, skips it. Dying between the send and this mark tells that destination twice, which the operator
     * accepted (JF-351).
     */
    public static synchronized void markDeliveredTo(String id, String destination) {
        update(events -> events.stream()
                        .map(e -> e.id().equals(id) && e.deliveredAt() == null ? e.withDeliveredTo(destination) : e)
                        .toList(),
                "A destination the notice that JClaw is back reached could not be marked told, so a later boot may "
                        + "tell it again");
    }

    /**
     * Ends the event's delivery: each destination was told or given up, or nobody is to be told. No boot takes it
     * again.
     *
     * @return whether it was marked; false when it is gone, already ended, or the file could not be written
     */
    public static synchronized boolean markDelivered(String id, Instant at) {
        return end(id, at, null);
    }

    /** Ends the delivery of an event a newer one is told in place of, since one notice says JClaw is back. */
    public static synchronized boolean markSuperseded(String id, String newer, Instant at) {
        return end(id, at, newer);
    }

    private static boolean end(String id, Instant at, @Nullable String newer) {
        try {
            var events = read();
            var match = events.stream().filter(e -> e.id().equals(id) && e.deliveredAt() == null).findFirst();
            if (match.isEmpty()) return false;
            write(events.stream().map(e -> e.id().equals(id) ? e.withDeliveredAt(at, newer) : e).toList());
            return true;
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(CATEGORY, "The notice that JClaw is back could not be marked done, so a later boot may "
                    + "deliver it again", e.toString());
            return false;
        }
    }

    /** Every event kept, oldest first: what a test reads back, since only a boot's claim reads the file in production. */
    public static synchronized List<SystemEvent> allForTest() {
        return readOrEmpty();
    }

    private static void update(UnaryOperator<List<SystemEvent>> change, String failure) {
        try {
            var events = read();
            var changed = change.apply(events);
            if (!changed.equals(events)) write(changed);
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(CATEGORY, failure, e.toString());
        }
    }

    private static List<SystemEvent> readOrEmpty() {
        try {
            return read();
        } catch (IOException | RuntimeException _) {
            return List.of();
        }
    }

    /** A hand-edited file would otherwise be read and refused at every boot. */
    private static void discardUnreadable() {
        try {
            Files.deleteIfExists(file());
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "An unreadable record of JClaw's restarts could not be removed", e.toString());
        }
    }

    private static List<SystemEvent> read() throws IOException {
        var file = file();
        if (!Files.exists(file)) return List.of();
        var root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        return root.getAsJsonArray("events").asList().stream().map(e -> fromJson(e.getAsJsonObject())).toList();
    }

    /** Through a temporary file, so a reader never sees half of one. */
    private static void write(List<SystemEvent> events) throws IOException {
        var array = new JsonArray();
        events.forEach(e -> array.add(toJson(e)));
        var root = new JsonObject();
        root.add("events", array);
        var file = file();
        Files.createDirectories(file.getParent());
        var tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, root.toString());
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static List<SystemEvent> pruned(List<SystemEvent> events) {
        int excess = events.size() - KEPT;
        if (excess <= 0) return events;
        var delivered = events.stream().filter(e -> e.deliveredAt() != null)
                .sorted(Comparator.comparing(SystemEvent::occurredAt)).toList();
        var dropped = delivered.subList(0, Math.min(excess, delivered.size())).stream().map(SystemEvent::id).toList();
        return events.stream().filter(e -> !dropped.contains(e.id())).toList();
    }

    private static JsonObject toJson(SystemEvent event) {
        var json = new JsonObject();
        json.addProperty("id", event.id());
        json.addProperty("kind", event.kind().subcommand());
        json.addProperty("occurredAt", event.occurredAt().toEpochMilli());
        json.addProperty("agent", event.agent());
        json.addProperty("conversationId", event.conversationId());
        json.addProperty("detail", event.detail());
        json.addProperty("stoppedAt", millis(event.stoppedAt()));
        json.addProperty("claimedBy", event.claimedBy());
        var told = new JsonArray();
        event.deliveredTo().forEach(told::add);
        json.add("deliveredTo", told);
        json.addProperty("supersededBy", event.supersededBy());
        json.addProperty("deliveredAt", millis(event.deliveredAt()));
        return json;
    }

    private static SystemEvent fromJson(JsonObject json) {
        var kind = Kind.forSubcommand(json.get("kind").getAsString());
        if (kind == null) throw new IllegalArgumentException("unknown kind " + json.get("kind"));
        return new SystemEvent(json.get("id").getAsString(), kind,
                Instant.ofEpochMilli(json.get("occurredAt").getAsLong()), text(json, "agent"),
                number(json, "conversationId"), text(json, "detail"), instant(json, "stoppedAt"),
                number(json, "claimedBy"), texts(json, "deliveredTo"), text(json, "supersededBy"),
                instant(json, "deliveredAt"));
    }

    private static List<String> texts(JsonObject json, String key) {
        var value = present(json, key);
        if (value == null) return List.of();
        var texts = new ArrayList<String>();
        value.getAsJsonArray().forEach(element -> texts.add(element.getAsString()));
        return texts;
    }

    private static @Nullable Long millis(@Nullable Instant at) {
        return at == null ? null : at.toEpochMilli();
    }

    private static @Nullable String text(JsonObject json, String key) {
        var value = present(json, key);
        return value == null ? null : value.getAsString();
    }

    private static @Nullable Long number(JsonObject json, String key) {
        var value = present(json, key);
        return value == null ? null : value.getAsLong();
    }

    private static @Nullable Instant instant(JsonObject json, String key) {
        var value = number(json, key);
        return value == null ? null : Instant.ofEpochMilli(value);
    }

    private static @Nullable JsonElement present(JsonObject json, String key) {
        var value = json.get(key);
        return value == null || value.isJsonNull() ? null : value;
    }
}
