import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.SidecarCapabilityProbe;
import services.SidecarCapabilityProbe.Snapshot;
import services.SidecarCapabilityProbe.State;
import services.UvProbe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The shared host-capability probe behind the imagegen and videogen Settings gates.
 *
 * <p>Most cases run against a sidecar directory that does not exist, which is the
 * situation the probe is written for: a fresh install has no sidecar, and the panel needs
 * a definite verdict rather than an exception or a spinner that never resolves. The
 * contract is that a missing sidecar reaches a terminal state carrying a reason.
 */
class SidecarCapabilityProbeTest extends UnitTest {

    private static SidecarCapabilityProbe probeForMissingSidecar() {
        return new SidecarCapabilityProbe("sidecar/does-not-exist", "probe-test", "test");
    }

    /** Wait for the async probe to leave PROBING, or fail loudly rather than hang. */
    private static State awaitTerminal(SidecarCapabilityProbe p) {
        var state = new AtomicReference<State>();
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            state.set(p.snapshot().state());
            assertFalse(state.get() == State.PROBING || state.get() == State.NEEDS_PROBE,
                    "probe never left " + state.get() + " — a panel polling this would spin forever");
        });
        return state.get();
    }

    @Test
    void aFreshProbeReportsThatItHasNotRunYet() {
        // NEEDS_PROBE is what makes the panel offer the button instead of a stale verdict.
        var p = probeForMissingSidecar();
        var snap = p.snapshot();

        assertEquals(State.NEEDS_PROBE, snap.state());
        assertNull(snap.error(), "nothing has failed yet, so there is nothing to report");
        assertNull(snap.capability(), "no capability is known before a probe runs");
    }

    @Test
    void snapshotIsSafeToPollRepeatedlyBeforeAnyProbe() {
        // The Settings panel polls this on a timer; it must not mutate state or throw.
        var p = probeForMissingSidecar();
        assertEquals(State.NEEDS_PROBE, p.snapshot().state());
        assertEquals(State.NEEDS_PROBE, p.snapshot().state());
        assertEquals(State.NEEDS_PROBE, p.snapshot().state());
    }

    @Test
    void probingAMissingSidecarReachesATerminalStateRatherThanHanging() {
        var p = probeForMissingSidecar();
        p.probe();
        var terminal = awaitTerminal(p);

        assertNotSame(State.PROBING, terminal);
        assertTrue(terminal == State.UNAVAILABLE || terminal == State.ERROR,
                "a sidecar that is not on disk cannot be READY; got " + terminal);
    }

    @Test
    void aFailedProbeSaysWhyRatherThanJustFailing() {
        // An operator seeing UNAVAILABLE with no reason has nothing to act on.
        var p = probeForMissingSidecar();
        p.probe();
        awaitTerminal(p);
        var snap = p.snapshot();

        // Not a disjunction with uvReason: that is non-null on every path (it reads
        // "available" on success), so the || made the assertion unconditionally true.
        assertNotNull(snap.error(), "a terminal failure must say what failed");
        assertNull(snap.capability(), "a failed probe must not claim a capability");
    }

    @Test
    void twoProbesOnTheSameInstanceStillLandOnATerminalState() {
        // Double-clicking the button in Settings must not wedge the probe.
        var p = probeForMissingSidecar();
        p.probe();
        p.probe();
        var terminal = awaitTerminal(p);

        assertTrue(terminal == State.UNAVAILABLE || terminal == State.ERROR, terminal.name());
    }

    @Test
    void aProbeReadsAsProbingUntilTheSidecarAnswersAndThenCarriesItsAnswer(@TempDir Path tmp) throws Exception {
        var answered = tmp.resolve("answered");
        var sidecar = List.of("sh", "-c",
                "until [ -e \"$0\" ]; do sleep 0.02; done; echo '{\"gpu\":\"stand-in\",\"free_vram_gb\":24}'",
                answered.toString());
        UvProbe.setForTest(new UvProbe.ProbeResult(true, "available"));
        try {
            var p = new SidecarCapabilityProbe("sidecar/image", "probe-test", "test");
            SidecarCapabilityProbe.callWithCommandForTest(sidecar, () -> {
                p.probe();
                return null;
            });
            assertEquals(new Snapshot(true, "available", State.PROBING, null, null), p.snapshot());

            Files.createFile(answered);
            assertEquals(State.READY, awaitTerminal(p));
            assertEquals(new Snapshot(true, "available", State.READY,
                    JsonParser.parseString("{\"gpu\":\"stand-in\",\"free_vram_gb\":24}").getAsJsonObject(), null), p.snapshot());
        } finally {
            UvProbe.setForTest(null);
        }
    }

    @Test
    void separateProbeInstancesDoNotShareState() {
        // imagegen and videogen each own one; a verdict for one must not answer for the other.
        var a = new SidecarCapabilityProbe("sidecar/does-not-exist-a", "probe-a", "a");
        var b = new SidecarCapabilityProbe("sidecar/does-not-exist-b", "probe-b", "b");

        a.probe();
        assertEquals(State.NEEDS_PROBE, b.snapshot().state(),
                "probing one sidecar must not mark the other as probed");
    }
}
