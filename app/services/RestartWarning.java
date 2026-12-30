package services;

import models.ChannelType;
import models.Message;
import org.jspecify.annotations.Nullable;
import utils.AotTraining;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Tells each chat still writing a reply that JClaw is going down, as a Linux reboot warns every session (JF-1766): the
 * reply ends as the Stop button ends it, with its text so far kept, and the person is asked to send the message again.
 * Nothing here holds a restart back.
 *
 * <p>It runs twice. {@link #beforeHandOff} warns ahead of a restart or a database command, while an open page can still
 * show it. {@link #asJClawStops} warns whatever replies once the stop has begun: under an upgrade, whose helper
 * downloads for minutes first, under a stop from a terminal, and in a chat that started its reply after the first
 * warning. The framework has closed every page's stream by then, so a web chat shows that one once JClaw is back.
 */
public final class RestartWarning {

    /** Names no product: a channel's reader can be a customer who knows only the agent. */
    public static final String RESTARTING = "The system is restarting, so this reply stops here. "
            + "Please send your message again in a minute.";
    /** For a stop nothing in JClaw asked for, which a start may or may not follow. */
    public static final String STOPPING = "The system is shutting down, so this reply stops here. "
            + "Please send your message again later.";

    /** How long the warnings may hold up the stop. A chat not told by then gets the next boot's note instead. */
    static final Duration SEND_LIMIT = Duration.ofSeconds(5);

    private static final String CATEGORY = "restart";

    /** What became of one live chat; {@link #ENDED} when its turn was over before the stop reached it. */
    private enum Outcome { TOLD, UNTOLD, ENDED }

    /** @param everyWebChat whether no web chat that was replying went without its warning */
    private record Warned(Set<Long> chats, boolean everyWebChat) {}

    private RestartWarning() {}

    /**
     * {@code warning} as a channel sends it. The person is asked to send the message again, and a step under way, such
     * as an email being sent, may have finished: nothing in JClaw takes it back.
     *
     * @param openCalls {@link ConversationTurnStream.Unsaved#openCalls}, whose names mean nothing to a customer
     */
    static String toPerson(String warning, List<String> openCalls) {
        return openCalls.isEmpty() ? warning : warning + " Its last step may already be done.";
    }

    /** {@code warning} as the chat's history keeps it, where the model that answers the message again reads it. */
    static String toModel(String warning, List<String> openCalls) {
        return openCalls.isEmpty() ? warning
                : "%s Its last step (%s) may already be done, so check that before doing it again."
                        .formatted(warning, String.join(", ", openCalls));
    }

    /**
     * Warns every live chat but the asker's, whose own notice tells it that JClaw is back. Each is then held, so what
     * waits in its queue runs after the next boot rather than being cut off too.
     *
     * @return the chats it holds, for {@link #letGo} should the hand-off fail
     */
    static Set<Long> beforeHandOff(@Nullable Long asker) {
        return warn(asker, RESTARTING).chats();
    }

    /** Lets the chats {@link #beforeHandOff} held run again, for a hand-off after which JClaw did not stop. */
    static void letGo(Set<Long> held) {
        held.forEach(ConversationQueue::releaseTurnEndHold);
    }

    /** Warns whatever still replies as JClaw stops: {@code jobs.ShutdownJob} calls it before it stops the channels. */
    public static void asJClawStops() {
        var event = SystemEvents.handedOff();
        var warned = warn(event == null ? null : event.conversationId(), event == null ? STOPPING : RESTARTING);
        if (!warned.everyWebChat() || AotTraining.thisJvm()) return;
        try {
            Files.createDirectories(webChatsWarned().getParent());
            Files.writeString(webChatsWarned(), "");
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "The next start cannot tell that the web chats were warned", e.toString());
        }
    }

    private static Path webChatsWarned() {
        return RestartService.restartFile("web-chats-warned");
    }

    /**
     * Whether the last stop warned every web chat it cut off, asked once by the boot after it. An unanswered web request
     * is then one whose turn failed, which its reader saw, and not one to call interrupted.
     */
    static boolean takeWebChatsWarned() {
        try {
            return Files.deleteIfExists(webChatsWarned());
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Whether the last stop warned the web chats could not be read", e.toString());
            return false;
        }
    }

    private static Warned warn(@Nullable Long asker, String warning) {
        Map<Long, String> live;
        try {
            live = Tx.inOwnTransaction(() -> liveChannels(asker));
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "The chats still replying could not be read, so none is warned that JClaw is "
                    + "going down", e.toString());
            return new Warned(Set.of(), false);
        }
        if (live.isEmpty()) return new Warned(Set.of(), true);
        var chats = new HashMap<Long, CompletableFuture<Outcome>>();
        live.forEach((id, channel) -> chats.put(id, stop(id, channel, warning)));
        // The JDK's delay thread times the wait, so this thread parks untimed (JDK-8373224).
        CompletableFuture.allOf(chats.values().toArray(CompletableFuture[]::new))
                .completeOnTimeout(null, SEND_LIMIT.toMillis(), TimeUnit.MILLISECONDS).join();
        var told = new ArrayList<Long>();
        var untold = new ArrayList<Long>();
        chats.forEach((id, outcome) -> {
            switch (outcome.getNow(Outcome.UNTOLD)) {
                case TOLD -> told.add(id);
                case UNTOLD -> untold.add(id);
                case ENDED -> { /* its reply is whole, so there is nothing to warn of */ }
            }
        });
        chats.forEach((id, outcome) -> {
            var taken = untold.contains(id) ? takeBack(id, warning) : null;
            // A channel's own retry can still reach the person, whom the next boot must then not tell again.
            if (taken != null) outcome.thenAccept(late -> {
                if (late == Outcome.TOLD) putBack(id, taken);
            });
        });
        EventLogger.info(CATEGORY, "JClaw is going down: %d chat(s) still writing a reply were warned%s"
                .formatted(told.size(), untold.isEmpty() ? "" : ", and %d could not be: %s"
                        .formatted(untold.size(), untold)));
        return new Warned(Set.copyOf(chats.keySet()),
                untold.stream().noneMatch(id -> ChannelType.WEB.value.equals(live.get(id))));
    }

    private static Map<Long, String> liveChannels(@Nullable Long asker) {
        return RestartService.liveConversations(asker).stream()
                .collect(Collectors.toUnmodifiableMap(chat -> chat.id, chat -> chat.channelType));
    }

    /**
     * Stops one chat's turn on a thread of its own: the marker must commit before the page is told the turn ended, which
     * it would not inside the restart request's transaction.
     */
    private static CompletableFuture<Outcome> stop(Long id, String channel, String warning) {
        var outcome = new CompletableFuture<Outcome>();
        Thread.ofVirtual().inheritInheritableThreadLocals(false).name("restart-warning").start(() -> {
            try {
                var sent = ConversationQueue.stopForRestart(id, channel, warning);
                if (sent == null) outcome.complete(Outcome.ENDED);
                else sent.thenAccept(told -> outcome.complete(Boolean.TRUE.equals(told) ? Outcome.TOLD : Outcome.UNTOLD));
            } catch (RuntimeException e) {
                EventLogger.warn(CATEGORY, "Conversation %d was not warned that JClaw is going down".formatted(id),
                        e.toString());
                outcome.complete(Outcome.UNTOLD);
            }
        });
        return outcome;
    }

    /**
     * Drops the warning a channel did not take from its chat, so the next boot finds the request open and notes it.
     *
     * @return what the warning said there, or null when none was dropped
     */
    private static @Nullable String takeBack(Long id, String warning) {
        try {
            return Tx.inOwnTransaction(() -> {
                Message newest = Message.find("conversation.id = ?1 ORDER BY createdAt DESC, id DESC", id).first();
                if (newest == null || !ConversationService.MESSAGE_KIND_STOP_MARKER.equals(newest.messageKind)
                        || newest.content == null || !newest.content.startsWith(warning)) return null;
                ConversationService.deleteMessage(newest.id);
                return newest.content;
            });
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Conversation %d could not be left for the note after the restart".formatted(id),
                    e.toString());
            return null;
        }
    }

    private static void putBack(Long id, String warned) {
        try {
            Tx.inOwnTransaction(() -> ConversationService.appendStopMarker(id, warned));
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Conversation %d was warned late, and may be told again after the restart"
                    .formatted(id), e.toString());
        }
    }
}
