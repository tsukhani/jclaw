import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.UvProbe;
import services.transcription.ModelPrefetchStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

class ModelPrefetchStoreTest extends UnitTest {

    @BeforeEach
    void uvIsThere() {
        UvProbe.setForTest(new UvProbe.ProbeResult(true, "uv 1"));
    }

    @AfterEach
    void restore() {
        UvProbe.setForTest(null);
    }

    @Test
    void everyModelHasARowInTheOrderAskedAlsoOneTheSidecarDoesNotName() {
        var asked = new ArrayList<String>();

        var rows = new Store().status(ids -> {
            asked.add(ids);
            return "{\"status\":{\"b\":{\"cached\":false,\"bytesOnDisk\":0}}}";
        });

        assertEquals(List.of("b,a"), asked);
        assertEquals(List.of(Map.entry("b", "NOT_DOWNLOADED null"),
                Map.entry("a", "UNAVAILABLE the sidecar reported no status for 'a'")), List.copyOf(rows.entrySet()));
    }

    @Test
    void aSidecarThatCannotBeReachedMakesEveryModelUnavailableWithTheReason() {
        var rows = new Store().status(_ -> {
            throw new IllegalStateException("it did not start");
        });

        assertEquals(Map.of("a", "UNAVAILABLE the sidecar unavailable: it did not start",
                "b", "UNAVAILABLE the sidecar unavailable: it did not start"), rows);
    }

    @Test
    void withoutUvTheSidecarIsNotAsked() {
        UvProbe.setForTest(new UvProbe.ProbeResult(false, "not found"));

        var rows = new Store().status(_ -> fail("asked the sidecar"));

        assertEquals(Map.of("a", "UNAVAILABLE speech requires the 'uv' launcher on PATH: not found",
                "b", "UNAVAILABLE speech requires the 'uv' launcher on PATH: not found"), rows);
    }

    private static final class Store extends ModelPrefetchStore<String> {

        Map<String, String> status(UnaryOperator<String> fetch) {
            return statusOf(List.of("b", "a"), "speech", "the sidecar", fetch);
        }

        @Override
        protected String buildStatus(String key, State state, long bytesDownloaded, @Nullable String engine,
                                     @Nullable String error) {
            return state + " " + error;
        }
    }
}
