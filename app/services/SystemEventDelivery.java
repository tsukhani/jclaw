package services;

import channels.Channel;
import channels.SlackChannel;
import channels.SlackWebApi;
import channels.TelegramChannel;
import channels.WhatsAppChannelFactory;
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

/**
 * Tells the operator, and the conversation whose turn asked, that JClaw is back after a hand-off that stopped it
 * (JF-351). The notice says what stopped JClaw, when it went down and came back, and how the hand-off ended as
 * jclaw.sh recorded it, which it does only once the new JVM answers: the boot holds the asker and waits for that
 * result off its own thread.
 */
public final class SystemEventDelivery {

    private static final String CATEGORY = "restart";

    /** How long a result is waited for, in one-second polls: jclaw.sh records it once JClaw answers. */
    static final int RESULT_POLLS = 180;

    private static final Duration POLL = Duration.ofSeconds(1);

    /** A hand-off stops its JVM within seconds; a JVM that ran on past this was not stopped by it. */
    static final Duration STALE_AFTER = InboundRecoverySweep.NOTE_LOOKBACK;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public enum Outcome { PENDING, SUCCEEDED, FAILED, UNRECORDED }

    /** How a hand-off ended, and the sentence a notice ends with. */
    public record Result(Outcome outcome, String text) {}

    private record Dm(String channelType, String peerId, Agent agent, @Nullable Channel channel,
                      @Nullable String slackToken) {}

    /** One of the operator's direct messages a notice goes to: on {@code channelType}, to {@code peerId}, by an agent. */
    public record OwnerDm(String channelType, String peerId, String agentName) {}

    private SystemEventDelivery() {}

    /**
     * The newest of the events a boot claimed, which one notice covers: the others share its stop or were superseded,
     * so they are marked delivered untold.
     */
    public static @Nullable SystemEvent newest(List<SystemEvent> claimed) {
        if (claimed.isEmpty()) return null;
        var newest = claimed.getLast();
        for (var event : claimed) {
            if (event.occurredAt().isAfter(newest.occurredAt())) newest = event;
        }
        for (var event : claimed) {
            if (event == newest) continue;
            SystemEvents.markDelivered(event.id(), AppClock.now());
            EventLogger.info(CATEGORY, "The %s recorded at %s is superseded by a later one, so it gets no notice of its own"
                    .formatted(event.kind().subcommand(), event.occurredAt()));
        }
        return newest;
    }

    /**
     * Deliver {@code event}'s notice once, and end {@code asker}'s hold after it: at once when its result is known,
     * else on a thread of its own once jclaw.sh records it.
     *
     * @param asker the conversation that asked, held for the notice; null when no conversation is told
     */
    public static void deliver(SystemEvent event, @Nullable HeldAsker asker) {
        var back = AppClock.now();
        var stoppedAt = event.stoppedAt();
        if (stoppedAt != null && stoppedAt.isAfter(event.occurredAt().plus(STALE_AFTER))) {
            SystemEvents.markDelivered(event.id(), back);
            EventLogger.info(CATEGORY, "The %s recorded at %s did not stop JClaw, which ran until %s, so nobody is told JClaw is back"
                    .formatted(event.kind().subcommand(), event.occurredAt(), stoppedAt));
            release(asker, false);
            return;
        }
        var result = resultOf(event, back);
        if (result.outcome() != Outcome.PENDING) {
            deliverNow(event, asker, result, back);
            return;
        }
        // A platform thread: it sleeps between polls, which a virtual thread must not do on a timed wait (JDK-8373224).
        Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("system-event-notice")
                .start(() -> deliverNow(event, asker, awaitResult(event, back), back));
    }

    private static Result awaitResult(SystemEvent event, Instant back) {
        for (int poll = 0; poll < RESULT_POLLS; poll++) {
            try {
                Thread.sleep(POLL);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                break;
            }
            var result = resultOf(event, back);
            if (result.outcome() != Outcome.PENDING) return result;
        }
        return new Result(Outcome.PENDING, "Its result was still not recorded %d minutes later."
                .formatted(RESULT_POLLS / 60));
    }

    private static void deliverNow(SystemEvent event, @Nullable HeldAsker asker, Result result, Instant back) {
        boolean told = false;
        try {
            if (!SystemEvents.markDelivered(event.id(), back)) return;
            var zone = TimezoneResolver.appZone();
            InboundRecoverySweep.Told toldAsker = null;
            if (asker != null) {
                toldAsker = InboundRecoverySweep.tellAsker(asker, notice(event, result, back, zone, true));
                told = toldAsker != null;
            }
            var dmNotice = notice(event, result, back, zone, false);
            int sent = tellOwners(dmNotice, toldAsker);
            EventLogger.info(CATEGORY, "Told the operator JClaw is back after the %s on %d direct message(s)"
                    .formatted(event.kind().subcommand(), sent));
            NotificationBus.publish(NotificationBus.BUS_SYSTEM_BACK, payload(event, result, back, dmNotice));
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "The notice that JClaw is back after the %s was not completed"
                    .formatted(event.kind().subcommand()), e.toString());
        } finally {
            release(asker, told);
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
        // A record from before the hand-off is an earlier restart's; a dev-mode restart writes none.
        if (read.isEmpty() || RestartNarrator.startedAt(file) < event.occurredAt().getEpochSecond()) {
            return unrecorded();
        }
        var progress = read.get();
        return switch (progress.state()) {
            case "done" -> new Result(Outcome.SUCCEEDED, "The restart succeeded.");
            case "failed" -> new Result(Outcome.FAILED, progress.failure().isBlank()
                    ? "The restart failed." : "The restart failed: " + sentence(progress.failure()));
            default -> new Result(Outcome.PENDING, "");
        };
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
        return switch (Objects.requireNonNullElse(last.phase(), "")) {
            case "done" -> new Result(Outcome.SUCCEEDED, sentenceOr(last.message(), "The " + noun + " succeeded."));
            case "failed" -> new Result(Outcome.FAILED, sentenceOr(last.message(), "The " + noun + " failed."));
            default -> new Result(Outcome.PENDING, "");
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
     * a group, since only the owner fields are read. The DM the asker was told in is skipped.
     *
     * @return how many were sent or queued for a connection
     */
    private static int tellOwners(String text, InboundRecoverySweep.@Nullable Told toldAsker) {
        List<Dm> targets = Tx.run(SystemEventDelivery::ownerDms);
        int sent = 0;
        for (var dm : targets) {
            if (isToldAsker(dm, toldAsker)) continue;
            Runnable undelivered = () -> EventLogger.warn(CATEGORY, dm.agent().name, dm.channelType(),
                    "The notice that JClaw is back was not delivered to the operator's direct message");
            try {
                var slackToken = dm.slackToken();
                var channel = dm.channel();
                if (slackToken != null) {
                    var outcome = SlackChannel.sendForDelivery(slackToken, dm.peerId(), text);
                    if (!outcome.ok()) {
                        undelivered.run();
                        continue;
                    }
                } else if (channel != null) {
                    channel.sendTextWhenConnected(dm.peerId(), text, dm.agent(), undelivered);
                } else {
                    undelivered.run();
                    continue;
                }
                sent++;
            } catch (RuntimeException e) {
                EventLogger.warn(CATEGORY, dm.agent().name, dm.channelType(),
                        "The notice that JClaw is back was not delivered to the operator's direct message: %s"
                                .formatted(e.getMessage()));
            }
        }
        return sent;
    }

    /** Where the operator is told JClaw is back: the owner of each enabled binding that names one. */
    public static List<OwnerDm> ownerDirectMessages() {
        return Tx.run(() -> ownerDms().stream().map(dm -> new OwnerDm(dm.channelType(), dm.peerId(), dm.agent().name))
                .toList());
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

    /** Whether {@code dm} is the conversation the asker's notice already reached. */
    private static boolean isToldAsker(Dm dm, InboundRecoverySweep.@Nullable Told told) {
        if (told == null || told.peerId() == null || !dm.channelType().equals(told.channelType())
                || !Objects.equals(dm.agent().id, told.agentId())) return false;
        var peer = told.peerId();
        var slackToken = dm.slackToken();
        if (slackToken != null) {
            // A Slack conversation is keyed by its D-channel, which the owner's user id opens.
            return peer.startsWith("D") && peer.equals(SlackWebApi.resolveChannelId(slackToken, dm.peerId()));
        }
        return digitsBeforeAt(peer).equals(digitsBeforeAt(dm.peerId())) && !peer.endsWith("@g.us");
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
        data.put("kind", event.kind().subcommand());
        data.put("requestedBy", event.requester());
        if (event.conversationId() != null) data.put("conversationId", event.conversationId());
        data.put("occurredAt", event.occurredAt().toString());
        data.put("downAt", event.wentDownAt().toString());
        data.put("backAt", back.toString());
        data.put("outcome", result.outcome().name().toLowerCase(Locale.ROOT));
        data.put("result", result.text());
        data.put("notice", notice);
        return data;
    }
}
