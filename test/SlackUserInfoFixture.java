import channels.SlackWebApi;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Stands in for Slack's {@code users.info} (JF-1246), so a test whose inbound Slack message starts a member-name lookup
 * reaches no Slack server, and records each member it was asked about. {@code close} puts back what it found.
 */
public final class SlackUserInfoFixture implements AutoCloseable {

    private static final Field FETCHER;
    static {
        try {
            FETCHER = SlackWebApi.class.getDeclaredField("userInfoFetcher");
            FETCHER.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException(e);
        }
    }

    private final SlackWebApi.UserInfoFetcher previous;
    private final List<String> asked = new CopyOnWriteArrayList<>();

    private SlackUserInfoFixture(SlackWebApi.UserInfoFetcher answer) {
        previous = swap((token, userId) -> {
            asked.add(userId);
            return answer.fetch(token, userId);
        });
    }

    /** Slack answers each lookup as {@code answer} does. */
    public static SlackUserInfoFixture answering(SlackWebApi.UserInfoFetcher answer) {
        return new SlackUserInfoFixture(answer);
    }

    /** Slack answers every lookup, naming no one. */
    public static SlackUserInfoFixture namingNoOne() {
        return answering((_, _) -> named(null));
    }

    public static SlackWebApi.UserNameLookup named(@Nullable String name) {
        return new SlackWebApi.UserNameLookup(name, null);
    }

    public static SlackWebApi.UserNameLookup refused(String error) {
        return new SlackWebApi.UserNameLookup(null, error);
    }

    /** The member ids looked up, in order. */
    public List<String> asked() {
        return List.copyOf(asked);
    }

    public int calls() {
        return asked.size();
    }

    @Override
    public void close() {
        swap(previous);
    }

    private static SlackWebApi.UserInfoFetcher swap(SlackWebApi.UserInfoFetcher next) {
        try {
            var was = (SlackWebApi.UserInfoFetcher) FETCHER.get(null);
            FETCHER.set(null, next);
            return was;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
