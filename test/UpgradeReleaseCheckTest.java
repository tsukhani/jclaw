import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import services.UpgradeService;
import utils.AppClock;
import utils.HttpFactories;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** When the release check asks GitHub, whose limit of 60 calls an hour every install behind one address shares. */
class UpgradeReleaseCheckTest extends UnitTest {

    private static final Instant START = Instant.parse("2026-12-29T03:00:00Z");
    private static final String REFUSED = "Could not check for a newer release: HTTP 403 for "
            + "https://api.github.com/repos/tsukhani/jclaw/releases/latest";

    /** The version GitHub's newest release has, or null while it refuses. */
    private @Nullable String published;
    private int asked;
    private final List<String> warnings = new ArrayList<>();

    @BeforeEach
    @AfterEach
    void forgetTheCheck() {
        UpgradeService.forgetReleaseCheckForTest();
    }

    @Test
    void aFailedCheckIsNotRepeatedForHalfAnHour() {
        assertNull(versionAt(Duration.ZERO));
        assertNull(versionAt(Duration.ofMinutes(1)));
        assertNull(versionAt(Duration.ofMinutes(30).minusSeconds(1)));
        assertEquals(1, asked);
        assertEquals(List.of(REFUSED), warnings);

        published = "99.0.0";
        assertEquals("99.0.0", versionAt(Duration.ofMinutes(30)));
        assertEquals(2, asked);
    }

    @Test
    void aFailedCheckKeepsAnsweringTheLastRelease() {
        published = "99.0.0";
        assertEquals("99.0.0", versionAt(Duration.ZERO));

        published = null;
        assertEquals("99.0.0", versionAt(Duration.ofMinutes(61)));
        assertEquals("99.0.0", versionAt(Duration.ofMinutes(62)));
        assertEquals(2, asked);
        assertEquals(List.of(REFUSED), warnings);
    }

    @Test
    void aReleaseFoundIsKeptForAnHour() {
        published = "99.0.0";
        assertEquals("99.0.0", versionAt(Duration.ZERO));

        published = "99.0.1";
        assertEquals("99.0.0", versionAt(Duration.ofHours(1).minusSeconds(1)));
        assertEquals(1, asked);
        assertEquals("99.0.1", versionAt(Duration.ofHours(1)));
        assertEquals(2, asked);
    }

    @Test
    void anOperatorsRecheckAsksGitHubSoonAfterAFailure() {
        assertNull(versionAt(Duration.ZERO));

        published = "99.0.0";
        assertEquals("99.0.0", at(Duration.ofMinutes(1), () -> UpgradeService.latestVersion(true)));
        assertEquals("99.0.0", versionAt(Duration.ofMinutes(2)));
        assertEquals(2, asked);
    }

    @Test
    void aRecheckThatFailsStartsTheHalfHourAgain() {
        assertNull(versionAt(Duration.ZERO));
        assertNull(at(Duration.ofMinutes(20), () -> UpgradeService.latestVersion(true)));

        assertNull(versionAt(Duration.ofMinutes(40)));
        assertEquals(2, asked);
    }

    @Test
    void anUpgradeToTheNewestReleaseAsksGitHubSoonAfterAFailure() {
        assertNull(versionAt(Duration.ZERO));

        published = "99.0.0";
        assertEquals("99.0.0", at(Duration.ofMinutes(1), UpgradeService::newestTarget));
        assertEquals(2, asked);
    }

    @Test
    void anUpgradeToTheNewestReleaseTakesTheOneTheOperatorWasShown() {
        published = "99.0.0";
        assertEquals("99.0.0", versionAt(Duration.ZERO));

        published = "99.0.1";
        assertEquals("99.0.0", at(Duration.ofMinutes(1), UpgradeService::newestTarget));
        assertEquals(1, asked);
    }

    @Test
    void anUpgradeToTheNewestReleaseIsRefusedWhileGitHubCannotBeReached() {
        var refused = assertThrows(IllegalStateException.class, () -> at(Duration.ZERO, UpgradeService::newestTarget));
        assertEquals("Cannot upgrade: could not reach GitHub to resolve the latest release.", refused.getMessage());
        assertEquals(1, asked);
    }

    @Test
    void anUpgradeToTheNewestReleaseIsRefusedWhenItRunsAlready() {
        published = UpgradeService.currentVersion();
        var refused = assertThrows(IllegalStateException.class, () -> at(Duration.ZERO, UpgradeService::newestTarget));
        assertEquals("Cannot upgrade: already running the latest release (" + published + ").", refused.getMessage());
    }

    private @Nullable String versionAt(Duration sinceStart) {
        return at(sinceStart, () -> UpgradeService.latestVersion(false));
    }

    /** {@code body}'s answer {@code sinceStart} after {@link #START}, with GitHub answering {@link #published}. */
    private <T> T at(Duration sinceStart, Supplier<T> body) {
        var answer = new ArrayList<T>();
        EventLogger.captureForTest(() -> AppClock.runWith(Clock.fixed(START.plus(sinceStart), ZoneOffset.UTC),
                        () -> answer.add(HttpFactories.callWith(github(), body))))
                .forEach(e -> warnings.add(e.message()));
        return answer.getFirst();
    }

    private OkHttpClient github() {
        Interceptor canned = chain -> {
            asked++;
            var body = published == null ? "{\"message\":\"API rate limit exceeded\"}"
                    : "{\"tag_name\":\"v" + published + "\",\"body\":\"Notes\"}";
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(published == null ? 403 : 200).message("canned")
                    .body(ResponseBody.create(body, MediaType.get("application/json"))).build();
        };
        return new OkHttpClient.Builder().addInterceptor(canned).build();
    }
}
