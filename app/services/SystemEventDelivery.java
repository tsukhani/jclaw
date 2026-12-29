package services;

import channels.Channel;
import channels.SlackChannel;
import channels.SlackWebApi;
import channels.TelegramChannel;
import channels.WhatsAppChannelFactory;
import io.opentelemetry.context.Context;
import mcp.McpElicitations;
import models.Agent;
import models.ChannelType;
import models.SlackBinding;
import models.TelegramBinding;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import services.InboundRecoverySweep.HeldAsker;
import services.SystemEvents.Kind;
import services.SystemEvents.SystemEvent;
import services.database.DatabaseService;
import utils.AppClock;
import utils.RestartNarrator;
import utils.RetryScheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Tells the operator, and the conversation whose turn asked, that JClaw is back after a hand-off that stopped it
 * (JF-351). The notice says what stopped JClaw, when it went down and came back, and how the hand-off ended as
 * jclaw.sh recorded it, which it does only once the new JVM answers: the boot holds the asker, and the notice waits
 * for that result and goes out on a thread of its own.
 *
 * <p>The operator's ruling on delivery (JF-351, 2026-12-05): only the newest event is told, each destination is
 * marked delivered once its own send succeeded, and a failed send is retried a few times during the boot before it
 * is given up. A boot that dies between a send and its mark tells that destination again at the next boot.
 */
public final class SystemEventDelivery {

    private static final String CATEGORY = "restart";

    /** How long a result is waited for, in one-second polls: jclaw.sh records it once JClaw answers. */
    static final int RESULT_POLLS = 180;

    private static final Duration POLL = Duration.ofSeconds(1);

    /**
     * The pauses before each retry of a destination's failed send, after which it is given up: a channel still
     * reconnecting at boot, or a provider's brief outage, is usually over within them.
     */
    static final List<Duration> RETRY_PAUSES =
            List.of(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(90));

    /**
     * How long after it went out a tab that opens or reconnects still shows the notice: a tab's event stream gives up
     * after about 7 minutes of reconnecting, and the operator who reloads it then still sees it.
     */
    static final Duration SHOWN_FOR = Duration.ofMinutes(10);

    /**
     * Test seam: when non-null, every pause this class takes, between the polls for a pending result and before a
     * send is retried, so a test runs the whole wait in moments. The notice still names the wait it stands for.
     */
    public static volatile @Nullable Duration pauseForTest;

    /** The last notice published, which {@link #recentNotice} serves to a tab that connected after it went out. */
    private record Published(Map<String, Object> payload, Instant at) {}

    private static volatile @Nullable Published lastPublished;

    /** The start of the message jclaw.sh records as a repair's "done" when the engine recovered only part of the file. */
    static final String REPAIR_INCOMPLETE = "Repair incomplete";

    /** A hand-off stops its JVM within seconds; a JVM that ran on past this was not stopped by it. */
    static final Duration STALE_AFTER = InboundRecoverySweep.NOTE_LOOKBACK;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public enum Outcome { PENDING, SUCCEEDED, FAILED, UNRECORDED }

    /** How a hand-off ended, and the sentence a notice ends with. */
    public record Result(Outcome outcome, String text) {}

    private record Dm(String channelType, String peerId, Agent agent, @Nullable Channel channel,
                      @Nullable String slackToken) {

        /** Its key in {@link SystemEvent#deliveredTo}. */
        String key() {
            return channelType + ":" + agent.id + ":" + peerId;
        }

        /** Without the bot token, which a log of this record would otherwise print. */
        @Override
        public String toString() {
            return "Dm[" + channelType + " " + peerId + " by " + agent.name + "]";
        }
    }

    /** A send that reports through exactly one of its callbacks, perhaps later and on another thread. */
    @FunctionalInterface
    private interface Send {
        void run(Runnable delivered, Runnable failed);
    }

    /**
     * One place the notice goes.
     *
     * @param key       its key in {@link SystemEvent#deliveredTo}
     * @param name      how a log line names it
     * @param giveUp    logs that it was not told
     * @param settled   runs once it is told or given up, with whether it was told
     */
    private record Destination(String key, String name, Send send, Runnable giveUp, Consumer<Boolean> settled) {}

    private SystemEventDelivery() {}

    /**
     * The newest of the events a boot claimed, which one notice covers: the others share its stop or were superseded,
     * so they are marked superseded untold.
     */
    public static @Nullable SystemEvent newest(List<SystemEvent> claimed) {
        if (claimed.isEmpty()) return null;
        var newest = claimed.getLast();
        for (var event : claimed) {
            if (event.occurredAt().isAfter(newest.occurredAt())) newest = event;
        }
        for (var event : claimed) {
            if (event == newest) continue;
            SystemEvents.markSuperseded(event.id(), newest.id(), AppClock.now());
            EventLogger.info(CATEGORY, "The %s recorded at %s is superseded by a later one, so it gets no notice of its own"
                    .formatted(event.kind().subcommand(), event.occurredAt()));
        }
        return newest;
    }

    /**
     * Deliver {@code event}'s notice to each destination not told yet, and end {@code asker}'s hold once its own send
     * is told or given up. The sends run on a thread of their own, so the boot never waits on a channel: at once when
     * the result is known, else once jclaw.sh records it.
     *
     * @param asker         the conversation that asked, held for the notice; null when no conversation is told
     * @param lastMessageAt the newest message the previous run saved ({@link InboundRecoverySweep#previousRunStopped}),
     *                      which stands in for when it stopped after a hard stop that stamped no event; null for none.
     *                      A run idle for over an hour before a hard stop therefore reads as having stopped earlier
     * @return the thread the sends run on, which ends once each has made its first attempt; null when there are none
     */
    public static @Nullable Thread deliver(SystemEvent event, @Nullable HeldAsker asker, @Nullable Instant lastMessageAt) {
        var back = AppClock.now();
        var stoppedAt = event.stoppedAt();
        var ranUntil = stoppedAt != null ? stoppedAt : lastMessageAt;
        if (ranUntil != null && ranUntil.isAfter(event.occurredAt().plus(STALE_AFTER))) {
            return untold(event, asker, back, "did not stop JClaw, which ran until " + ranUntil);
        }
        var result = resultOf(event, back);
        // jclaw.sh gave up before its stop step (a failed download, a checksum mismatch), and JClaw ran on until
        // something else stopped it.
        if (result.outcome() == Outcome.FAILED && ranUntil != null && recordedBefore(event.kind(), ranUntil)) {
            return untold(event, asker, back, "failed before it stopped JClaw, which ran until " + ranUntil);
        }
        // Read here: a ScopedValue clock binding does not cross to the notice's thread.
        var clock = AppClock.clock();
        if (result.outcome() != Outcome.PENDING) {
            return noticeThread(() -> deliverNow(event, asker, result, back, clock));
        }
        var poll = Objects.requireNonNullElse(pauseForTest, POLL);
        // A platform thread: it sleeps between polls, which a virtual thread must not do on a timed wait (JDK-8373224).
        return Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("system-event-notice").start(() -> {
            var awaited = awaitResult(event, back, poll);
            // The notice reads and writes the database, and an H2 read on an interrupted thread closes its file.
            if (Thread.interrupted()) {
                EventLogger.info(CATEGORY, "The wait for the %s's result was interrupted, so its notice goes without it"
                        .formatted(event.kind().subcommand()));
            }
            deliverNow(event, asker, awaited, back, clock);
        });
    }

    /** Marks {@code event} delivered with nobody told, since it did not bring JClaw down. */
    private static @Nullable Thread untold(SystemEvent event, @Nullable HeldAsker asker, Instant back, String why) {
        SystemEvents.markDelivered(event.id(), back);
        EventLogger.info(CATEGORY, "The %s recorded at %s %s, so nobody is told JClaw is back"
                .formatted(event.kind().subcommand(), event.occurredAt(), why));
        // The asker's interrupt note, which release sends, is a channel send too.
        return asker == null ? null : noticeThread(() -> release(asker, false));
    }

    /**
     * A virtual thread, since nothing on it waits on a timer: a channel waits out a rate limit untimed, on
     * {@link RetryScheduler}.
     */
    private static Thread noticeThread(Runnable sends) {
        return Thread.ofVirtual().inheritInheritableThreadLocals(false).name("system-event-notice")
                .start(Context.current().wrap(sends));
    }

    private static Result awaitResult(SystemEvent event, Instant back, Duration poll) {
        for (int i = 0; i < RESULT_POLLS; i++) {
            try {
                Thread.sleep(poll);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return new Result(Outcome.PENDING, "Its result was not recorded yet.");
            }
            var result = resultOf(event, back);
            if (result.outcome() != Outcome.PENDING) return result;
        }
        return new Result(Outcome.PENDING, "Its result was still not recorded %d minutes later."
                .formatted(POLL.multipliedBy(RESULT_POLLS).toMinutes()));
    }

    private static void deliverNow(SystemEvent event, @Nullable HeldAsker asker, Result result, Instant back,
                                   Clock clock) {
        boolean askerSending = false;
        boolean askerTold = false;
        try {
            var pending = SystemEvents.pending(event.id());
            if (pending == null) return;
            var zone = TimezoneResolver.appZone();
            var destinations = new ArrayList<Destination>();
            InboundRecoverySweep.Told toldAsker = null;
            if (asker != null) {
                var key = askerKey(asker.conversationId());
                if (pending.deliveredTo().contains(key)) {
                    toldAsker = InboundRecoverySweep.toldEarlier(asker.conversationId());
                    askerTold = true;
                } else {
                    var text = notice(event, result, back, zone, true);
                    toldAsker = InboundRecoverySweep.appendNotice(asker, text);
                    askerTold = toldAsker != null;
                    if (askerTold) destinations.add(askerDestination(asker, key, text));
                }
            }
            var dmNotice = notice(event, result, back, zone, false);
            var dms = ownerDestinations(dmNotice, toldAsker, pending.deliveredTo());
            destinations.addAll(dms);
            askerSending = destinations.size() > dms.size();
            // Before start, which makes each first send in line: three direct messages held the web tab 4.3 s.
            publish(payload(event, result, back, dmNotice), clock.instant());
            start(event, destinations, clock);
            EventLogger.info(CATEGORY, "Telling the operator JClaw is back after the %s on %d direct message(s)"
                    .formatted(event.kind().subcommand(), dms.size()));
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "The notice that JClaw is back after the %s was not completed"
                    .formatted(event.kind().subcommand()), e.toString());
        } finally {
            // An asker whose notice is being sent is released once that send is told or given up.
            if (!askerSending) release(asker, askerTold);
        }
    }

    /** An asker the notice did not reach gets what any conversation the restart cut off gets, then its queue runs. */
    private static void release(@Nullable HeldAsker asker, boolean told) {
        if (asker == null) return;
        try {
            if (!told) InboundRecoverySweep.noteInstead(asker);
        } finally {
            ConversationQueue.handOn(asker.conversationId(), asker.generation());
        }
    }

    private static String askerKey(long conversationId) {
        return "conversation:" + conversationId;
    }

    /**
     * The asker's notice is in its conversation already, so its queue runs after the send whether or not the channel
     * took it: the agent reads the notice there on its next turn.
     */
    private static Destination askerDestination(HeldAsker asker, String key, String text) {
        var name = "conversation %d, which asked for it".formatted(asker.conversationId());
        return new Destination(key, name,
                (delivered, failed) -> InboundRecoverySweep.sendNotice(asker, text, delivered, failed),
                () -> EventLogger.warn(CATEGORY, "The notice that JClaw is back was not delivered to %s, after %d attempts"
                        .formatted(name, attempts())),
                _ -> release(asker, true));
    }

    /**
     * Sends each destination's notice, retrying a failed one after each of {@link #RETRY_PAUSES}, and ends the event's
     * delivery once every destination is told or given up. The first attempts run on this thread, each until its send
     * ends, so never on the boot's.
     */
    private static void start(SystemEvent event, List<Destination> destinations, Clock clock) {
        if (destinations.isEmpty()) {
            SystemEvents.markDelivered(event.id(), clock.instant());
            return;
        }
        var unsettled = new AtomicInteger(destinations.size());
        Runnable settledOne = () -> {
            if (unsettled.decrementAndGet() == 0) SystemEvents.markDelivered(event.id(), clock.instant());
        };
        for (var destination : destinations) attempt(event, destination, 1, settledOne);
    }

    private static void attempt(SystemEvent event, Destination destination, int attempt, Runnable settledOne) {
        var reported = new AtomicBoolean();
        Runnable delivered = () -> {
            if (!reported.compareAndSet(false, true)) return;
            SystemEvents.markDeliveredTo(event.id(), destination.key());
            settle(destination, true, settledOne);
        };
        Runnable failed = () -> {
            if (reported.compareAndSet(false, true)) retryOrGiveUp(event, destination, attempt, settledOne);
        };
        try {
            destination.send().run(delivered, failed);
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "The notice that JClaw is back could not be sent to %s: %s"
                    .formatted(destination.name(), e.getMessage()));
            failed.run();
        }
    }

    private static void retryOrGiveUp(SystemEvent event, Destination destination, int attempt, Runnable settledOne) {
        if (attempt > RETRY_PAUSES.size()) {
            // Off the thread that reported it, which may be the retry scheduler's one: settling writes the event file
            // and can hand the asker's queue on.
            Thread.ofVirtual().inheritInheritableThreadLocals(false).name("system-event-notice-given-up").start(() -> {
                destination.giveUp().run();
                settle(destination, false, settledOne);
            });
            return;
        }
        var pause = Objects.requireNonNullElse(pauseForTest, RETRY_PAUSES.get(attempt - 1));
        EventLogger.info(CATEGORY, "The notice that JClaw is back was not delivered to %s; trying again in %d s"
                .formatted(destination.name(), RETRY_PAUSES.get(attempt - 1).toSeconds()));
        // The scheduler's one thread only times the pause: a send can take as long as its channel's own retries.
        RetryScheduler.schedule(() -> Thread.ofVirtual().inheritInheritableThreadLocals(false)
                .name("system-event-notice-retry")
                .start(() -> attempt(event, destination, attempt + 1, settledOne)), pause.toMillis());
    }

    private static void settle(Destination destination, boolean told, Runnable settledOne) {
        try {
            destination.settled().accept(told);
        } finally {
            settledOne.run();
        }
    }

    private static int attempts() {
        return RETRY_PAUSES.size() + 1;
    }

    private static void publish(Map<String, Object> payload, Instant at) {
        lastPublished = new Published(payload, at);
        NotificationBus.publishDetached(NotificationBus.BUS_SYSTEM_BACK, payload);
    }

    /**
     * The {@code system.back} payload this JVM last published, while a tab that opens or reconnects should still
     * show it: the event stream replays nothing, so a tab that was reconnecting when it went out reads it here.
     *
     * @return the payload, or null when none was published within {@link #SHOWN_FOR} of {@code now}
     */
    public static @Nullable Map<String, Object> recentNotice(Instant now) {
        var published = lastPublished;
        if (published == null || now.isAfter(published.at().plus(SHOWN_FOR))) return null;
        return published.payload();
    }

    /** Forgets the last notice published, which outlives a test class in its JVM. */
    public static void forgetPublishedForTest() {
        lastPublished = null;
    }

    /** How {@code event} ended, from the file jclaw.sh writes for its kind. */
    public static Result resultOf(SystemEvent event, Instant now) {
        return switch (event.kind()) {
            case RESTART -> restartResult(event, now);
            case UPGRADE -> upgradeResult(event);
            case RESTORE, REPAIR, COMPACT -> databaseResult(event);
        };
    }

    private static Result restartResult(SystemEvent event, Instant now) {
        var file = RestartService.statusFile();
        var read = RestartNarrator.readProgress(file, now.getEpochSecond());
        var startedAt = RestartNarrator.startedAt(file);
        // A record from before the hand-off is an earlier restart's; a dev-mode restart writes none.
        if (read.isEmpty() || startedAt < event.occurredAt().getEpochSecond()) {
            return unrecorded();
        }
        var progress = read.orElseThrow();
        return switch (progress.state()) {
            case "done" -> new Result(Outcome.SUCCEEDED,
                    restartSucceeded(event, startedAt, progress.finishedAt()));
            case "failed" -> new Result(Outcome.FAILED, progress.failure().isBlank()
                    ? "The restart failed." : "The restart failed: " + sentence(progress.failure()));
            default -> new Result(Outcome.PENDING, "");
        };
    }

    /**
     * Gives the whole time, since the stop a notice names comes only once the open requests have ended (JF-1553). A
     * restart that began after that stop is a later one, run because the first failed, and its time is not this one's.
     * A hard stop records no stop, so whose time it is cannot be told; the notice then counts from the hand-off anyway.
     */
    private static String restartSucceeded(SystemEvent event, long startedAt, long finishedAt) {
        return finishedAt > startedAt && startedAt <= event.wentDownAt().getEpochSecond()
                ? "The restart took %s in all and succeeded."
                        .formatted(McpElicitations.spoken(Duration.ofSeconds(finishedAt - startedAt)))
                : "The restart succeeded.";
    }

    private static Result upgradeResult(SystemEvent event) {
        var status = UpgradeService.status();
        if (status == null || !startedSince(status.startedAt(), event)) return unrecorded();
        var phase = Objects.requireNonNullElse(status.phase(), "");
        return switch (phase) {
            case "done" -> new Result(Outcome.SUCCEEDED, sentenceOr(status.message(), "The upgrade succeeded."));
            case "failed", "rolled-back" -> new Result(Outcome.FAILED, sentenceOr(status.message(), "The upgrade failed."));
            default -> new Result(Outcome.PENDING, "");
        };
    }

    private static Result databaseResult(SystemEvent event) {
        var last = DatabaseService.lastOperation();
        if (last == null || !event.kind().subcommand().equals(last.op()) || !startedSince(last.startedAt(), event)) {
            return unrecorded();
        }
        var noun = noun(event.kind());
        var message = last.message();
        return switch (Objects.requireNonNullElse(last.phase(), "")) {
            case "done" -> message != null && message.startsWith(REPAIR_INCOMPLETE)
                    ? new Result(Outcome.FAILED, sentence(message))
                    : new Result(Outcome.SUCCEEDED, sentenceOr(message, "The " + noun + " succeeded."));
            case "failed" -> new Result(Outcome.FAILED, sentenceOr(message, "The " + noun + " failed."));
            default -> new Result(Outcome.PENDING, "");
        };
    }

    /** Whether jclaw.sh last wrote {@code kind}'s result file before {@code at}; false when it cannot be read. */
    private static boolean recordedBefore(Kind kind, Instant at) {
        try {
            return Files.getLastModifiedTime(statusFile(kind)).toInstant().isBefore(at);
        } catch (IOException _) {
            return false;
        }
    }

    private static Path statusFile(Kind kind) {
        return switch (kind) {
            case RESTART -> RestartService.statusFile();
            case UPGRADE -> UpgradeService.statusFile();
            case RESTORE, REPAIR, COMPACT -> DatabaseService.statusFile();
        };
    }

    /** jclaw.sh stamps whole seconds, so a run it began just after the hand-off can read as the same second. */
    private static boolean startedSince(@Nullable String startedAt, SystemEvent event) {
        if (startedAt == null || startedAt.isBlank()) return false;
        try {
            return Instant.parse(startedAt).getEpochSecond() >= event.occurredAt().getEpochSecond();
        } catch (DateTimeParseException _) {
            return false;
        }
    }

    private static Result unrecorded() {
        return new Result(Outcome.UNRECORDED, "No result was recorded for it.");
    }

    /**
     * The notice: what stopped JClaw and who asked, when it went down and came back, and how it ended.
     *
     * @param toAsker true for the conversation that asked, which is told the hand-off was its own
     */
    public static String notice(SystemEvent event, Result result, Instant back, ZoneId zone, boolean toAsker) {
        var noun = noun(event.kind());
        var opening = toAsker || event.agent() == null
                ? "JClaw is back after the %s you asked for.".formatted(noun)
                : "JClaw is back after the %s agent %s asked for.".formatted(noun, event.agent());
        var down = event.wentDownAt().atZone(zone);
        var up = back.atZone(zone);
        var format = down.toLocalDate().equals(up.toLocalDate()) ? TIME : DATE_TIME;
        return "%s It went down at %s and was back at %s (%s). %s".formatted(opening, format.format(down),
                format.format(up), zone.getId(), result.text());
    }

    private static String noun(Kind kind) {
        return switch (kind) {
            case RESTART -> "restart";
            case UPGRADE -> "upgrade";
            case RESTORE -> "database restore";
            case REPAIR -> "database repair";
            case COMPACT -> "database compaction";
        };
    }

    private static String sentenceOr(@Nullable String message, String fallback) {
        return message == null || message.isBlank() ? fallback : sentence(message);
    }

    private static String sentence(String text) {
        var trimmed = text.strip();
        return trimmed.endsWith(".") || trimmed.endsWith("!") || trimmed.endsWith("?") ? trimmed : trimmed + ".";
    }

    /**
     * The operator's own DM on each enabled binding that names one, sent by the agent bound there: never a guest's or
     * a group, since only the owner fields are read. The DM the asker was told in is skipped, and so is one an
     * earlier boot told.
     */
    private static List<Destination> ownerDestinations(String text, InboundRecoverySweep.@Nullable Told toldAsker,
                                                       List<String> toldBefore) {
        List<Dm> dms = Tx.run(SystemEventDelivery::ownerDms);
        var destinations = new ArrayList<Destination>();
        for (var dm : dms) {
            if (toldBefore.contains(dm.key())) continue;
            if (toldAsker != null
                    && isToldAsker(dm.channelType(), dm.peerId(), dm.agent().id, dm.slackToken(), toldAsker)) continue;
            destinations.add(new Destination(dm.key(),
                    "the operator's %s direct message from agent %s".formatted(dm.channelType(), dm.agent().name),
                    (delivered, failed) -> sendDm(dm, text, delivered, failed),
                    () -> EventLogger.warn(CATEGORY, dm.agent().name, dm.channelType(),
                            ("The notice that JClaw is back was not delivered to the operator's direct message after "
                                    + "%d attempts").formatted(attempts())),
                    _ -> {}));
        }
        return destinations;
    }

    private static void sendDm(Dm dm, String text, Runnable delivered, Runnable failed) {
        var slackToken = dm.slackToken();
        var channel = dm.channel();
        if (slackToken != null) {
            if (SlackChannel.sendForDelivery(slackToken, dm.peerId(), text).ok()) {
                delivered.run();
            } else {
                failed.run();
            }
        } else if (channel != null) {
            channel.sendTextWhenConnected(dm.peerId(), text, dm.agent(), delivered, failed);
        } else {
            failed.run();
        }
    }

    private static List<Dm> ownerDms() {
        var dms = new ArrayList<Dm>();
        for (var binding : TelegramBinding.findAllEnabled()) {
            // A bot token that did not decrypt reads as null (JCLAW-1455), and forToken refuses one.
            if (isBlank(binding.telegramUserId) || binding.botToken == null || binding.agent == null) continue;
            dms.add(new Dm(ChannelType.TELEGRAM.value, binding.telegramUserId, binding.agent,
                    TelegramChannel.forToken(binding.botToken), null));
        }
        for (var binding : SlackBinding.findAllEnabled()) {
            if (isBlank(binding.ownerUserId) || isBlank(binding.botToken) || binding.agent == null) continue;
            dms.add(new Dm(ChannelType.SLACK.value, binding.ownerUserId, binding.agent, null, binding.botToken));
        }
        for (var binding : WhatsAppBinding.findAllEnabled()) {
            // A Cloud API binding's default target may be a customer, so only WhatsApp Web's owner number is the operator.
            if (binding.transport != WhatsAppTransport.WHATSAPP_WEB || isBlank(binding.ownerNumber)
                    || binding.agent == null) continue;
            dms.add(new Dm(ChannelType.WHATSAPP.value, binding.proactiveTarget(), binding.agent,
                    WhatsAppChannelFactory.forBinding(binding), null));
        }
        return dms;
    }

    /**
     * Whether the owner's direct message on {@code channelType}, to {@code ownerPeer} by the agent {@code agentId}, is
     * the conversation the asker's notice already reached, so the owner is not told twice.
     *
     * @param slackToken the binding's bot token on Slack, which opens the owner's DM; null elsewhere
     */
    public static boolean isToldAsker(String channelType, String ownerPeer, @Nullable Long agentId,
                                      @Nullable String slackToken, InboundRecoverySweep.Told told) {
        var peer = told.peerId();
        if (peer == null || !channelType.equals(told.channelType()) || !Objects.equals(agentId, told.agentId())) {
            return false;
        }
        if (slackToken != null) {
            // A Slack conversation is keyed by its D-channel, which the owner's user id opens.
            return peer.startsWith("D") && peer.equals(SlackWebApi.resolveChannelId(slackToken, ownerPeer));
        }
        return digitsBeforeAt(peer).equals(digitsBeforeAt(ownerPeer)) && !peer.endsWith("@g.us");
    }

    private static String digitsBeforeAt(String peer) {
        int at = peer.indexOf('@');
        return (at < 0 ? peer : peer.substring(0, at)).replaceAll("\\D", "");
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }

    private static Map<String, Object> payload(SystemEvent event, Result result, Instant back, String notice) {
        var data = new LinkedHashMap<String, Object>();
        data.put("id", event.id());
        data.put("kind", event.kind().subcommand());
        data.put("requestedBy", event.requester());
        if (event.conversationId() != null) data.put("conversationId", event.conversationId());
        if (event.detail() != null) data.put("detail", event.detail());
        data.put("occurredAt", event.occurredAt().toString());
        data.put("downAt", event.wentDownAt().toString());
        data.put("backAt", back.toString());
        data.put("outcome", result.outcome().name().toLowerCase(Locale.ROOT));
        data.put("result", result.text());
        data.put("notice", notice);
        return data;
    }
}
