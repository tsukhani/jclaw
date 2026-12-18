package channels;

import io.opentelemetry.context.Context;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Slack members' names for the Queue panel (JF-1246). Slack's message events carry no {@code user_profile}, so a
 * member's name comes from {@code users.info}, asked on a virtual thread of its own the first time a message of theirs
 * gets past a binding's access policy: no message waits on Slack, so that message goes unnamed and their later ones
 * carry the name. A lookup needs the {@code users:read} scope.
 */
public final class SlackMemberNames {

    /** Members held across every binding at once; the one read least recently goes first. */
    public static final int MAX_MEMBERS = 2048;
    /** How long a name is served before the member's next message asks Slack again, so a rename shows within it. */
    public static final Duration NAME_TTL = Duration.ofMinutes(15);
    /**
     * How long a failed lookup is served: a scope added and granted by a reinstall shows within it, and while the scope
     * is missing each member costs one refused call per period rather than one per message.
     */
    public static final Duration FAILURE_TTL = Duration.ofMinutes(1);

    private static final String CATEGORY_CHANNEL = "channel";
    private static final String CHANNEL_SLACK = "slack";

    /**
     * What one lookup answered for a member, served until {@code until}.
     *
     * @param name null when Slack named no one or the lookup failed
     */
    public record Held(@Nullable String name, Instant until) {}

    private static final Map<String, Held> HELD = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Held> eldest) {
            return size() > MAX_MEMBERS;
        }
    };
    private static final Set<String> FILLING = ConcurrentHashMap.newKeySet();
    /** Bindings whose failed lookup has been logged: one WARN each, not one per member or message. */
    private static final Set<Long> WARNED = ConcurrentHashMap.newKeySet();

    private SlackMemberNames() {}

    /**
     * The name held for member {@code userId} of the binding, or null. When none is held, a lookup starts on a
     * virtual thread for the member's later messages, unless one is running already; this call never waits on Slack.
     */
    public static @Nullable String nameOrFill(long bindingId, @Nullable String teamId, @Nullable String botToken,
                                              @Nullable String userId) {
        if (botToken == null || botToken.isBlank() || userId == null || userId.isBlank()) return null;
        var key = key(bindingId, teamId, userId);
        var askedAt = AppClock.now();
        var held = held(key, askedAt);
        if (held != null) return held.name();
        if (!FILLING.add(key)) return null;
        // A lookup that finished between the read above and the add left its answer there.
        held = held(key, askedAt);
        if (held != null) {
            FILLING.remove(key);
            return held.name();
        }
        // The seam is read here, on the caller's thread, so a lookup still running when a test puts the live call
        // back asks the stub that test installed.
        var fetcher = SlackWebApi.userInfoFetcher;
        Thread.ofVirtual().name("slack-member-name").start(Context.current().wrap(() -> {
            try {
                fill(fetcher, bindingId, teamId, botToken, userId, askedAt);
            } finally {
                FILLING.remove(key);
            }
        }));
        return null;
    }

    /** What is held for member {@code userId} of the binding now, or null when nothing is, or it has expired. */
    public static @Nullable Held held(long bindingId, @Nullable String teamId, String userId) {
        return held(key(bindingId, teamId, userId), AppClock.now());
    }

    /** Ask Slack for member {@code userId}'s name now, on this thread, and hold the answer as a message's lookup does. */
    public static @Nullable String lookUp(long bindingId, @Nullable String teamId, String botToken, String userId) {
        return fill(SlackWebApi.userInfoFetcher, bindingId, teamId, botToken, userId, AppClock.now());
    }

    private static @Nullable String fill(SlackWebApi.UserInfoFetcher fetcher, long bindingId, @Nullable String teamId,
                                         String botToken, String userId, Instant askedAt) {
        var answer = SlackWebApi.userName(fetcher, botToken, userId);
        var failure = answer.error();
        if (failure != null && WARNED.add(bindingId)) {
            EventLogger.warn(CATEGORY_CHANNEL, null, CHANNEL_SLACK,
                    "Slack binding %d cannot look up its members' names: %s".formatted(bindingId,
                            SlackWebApi.missingScope(failure)
                                    ? "the Slack app is missing the users:read scope. Add it under OAuth & "
                                            + "Permissions → Bot Token Scopes, then reinstall the app to the workspace."
                                    : "users.info failed (%s).".formatted(failure)));
        }
        var held = new Held(answer.name(), askedAt.plus(failure == null ? NAME_TTL : FAILURE_TTL));
        synchronized (HELD) {
            HELD.put(key(bindingId, teamId, userId), held);
        }
        return answer.name();
    }

    private static @Nullable Held held(String key, Instant now) {
        synchronized (HELD) {
            var held = HELD.get(key);
            if (held == null || now.isBefore(held.until())) return held;
            HELD.remove(key);
            return null;
        }
    }

    /** A member id is unique only within its workspace, and a binding's token can move to another one. */
    private static String key(long bindingId, @Nullable String teamId, String userId) {
        return bindingId + ":" + (teamId == null ? "" : teamId) + ":" + userId;
    }
}
