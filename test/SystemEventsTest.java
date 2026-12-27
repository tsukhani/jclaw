import com.tngtech.archunit.core.importer.ClassFileImporter;
import jobs.ShutdownJob;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import services.SystemEvents;
import services.SystemEvents.Kind;
import services.SystemEvents.SystemEvent;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * JF-351: the record a hand-off leaves for the boot that follows it, which tells each destination of the newest event
 * once its send succeeded.
 */
class SystemEventsTest extends UnitTest {

    private static final Instant HANDED_OFF = Instant.parse("2030-01-01T00:00:00Z");
    private static final long BOOT = HANDED_OFF.plusSeconds(10).toEpochMilli();
    private static final long NEXT_BOOT = BOOT + 60_000;

    @BeforeEach
    void startWithoutAFile() throws IOException {
        Files.deleteIfExists(SystemEvents.file());
    }

    @AfterEach
    void leaveNoFile() throws IOException {
        Files.deleteIfExists(SystemEvents.file());
    }

    @Test
    void anEventReadsBackAsItWasRecordedWithEveryField() {
        var recorded = recordAt(HANDED_OFF, Kind.RESTORE, "main", 42L, "jclaw-20291231T235900Z.zip");
        var newer = recordAt(HANDED_OFF.plusSeconds(1), Kind.RESTART, null, null, null);
        SystemEvents.markStopped(HANDED_OFF.plusSeconds(2), HANDED_OFF);
        SystemEvents.claim(HANDED_OFF.plusSeconds(10), BOOT);
        SystemEvents.markDeliveredTo(recorded.id(), "conversation:42");
        SystemEvents.markDeliveredTo(recorded.id(), "telegram:7:111");
        SystemEvents.markSuperseded(recorded.id(), newer.id(), HANDED_OFF.plusSeconds(30));

        assertEquals(new SystemEvent(recorded.id(), Kind.RESTORE, HANDED_OFF, "main", 42L,
                        "jclaw-20291231T235900Z.zip", HANDED_OFF.plusSeconds(2), BOOT,
                        List.of("conversation:42", "telegram:7:111"), newer.id(), HANDED_OFF.plusSeconds(30)),
                SystemEvents.allForTest().getFirst());
    }

    @Test
    void eachDestinationIsMarkedOnceAndOnlyWhileTheEventsDeliveryHasNotEnded() {
        var event = recordAt(HANDED_OFF, Kind.RESTART, "main", 42L, null);

        SystemEvents.markDeliveredTo(event.id(), "telegram:7:111");
        SystemEvents.markDeliveredTo(event.id(), "telegram:7:111");
        var pending = SystemEvents.pending(event.id());
        SystemEvents.markDelivered(event.id(), HANDED_OFF.plusSeconds(30));
        SystemEvents.markDeliveredTo(event.id(), "slack:8:U444");

        assertEquals(List.of("telegram:7:111"), pending == null ? null : pending.deliveredTo());
        assertEquals(List.of("telegram:7:111"), SystemEvents.allForTest().getFirst().deliveredTo(),
                "a send that succeeds after the delivery ended changes nothing");
        assertNull(SystemEvents.pending(event.id()), "its delivery has ended");
        assertNull(SystemEvents.pending("no-such-event"));
    }

    @Test
    void anEventWithoutTheDeliveryFieldsHasToldNobodyAndIsSupersededByNone() throws IOException {
        Files.createDirectories(SystemEvents.file().getParent());
        Files.writeString(SystemEvents.file(), "{\"events\":[{\"id\":\"x\",\"kind\":\"restart\",\"occurredAt\":"
                + HANDED_OFF.toEpochMilli() + "}]}");

        assertEquals(List.of(new SystemEvent("x", Kind.RESTART, HANDED_OFF, null, null, null, null, null, List.of(),
                null, null)), SystemEvents.allForTest());
    }

    @Test
    void aBootTakesEachUndeliveredEventFromBeforeItOnceAndADeadBootsEventGoesToTheNext() {
        var first = recordAt(HANDED_OFF, Kind.RESTART, null, null, null);
        var second = recordAt(HANDED_OFF.plusSeconds(1), Kind.UPGRADE, null, null, "1.0.40");
        var cutoff = HANDED_OFF.plusSeconds(10);

        assertEquals(List.of(first.id(), second.id()), ids(SystemEvents.claim(cutoff, BOOT)));
        assertEquals(List.of(), SystemEvents.claim(cutoff, BOOT), "a dev-mode reload of the same JVM takes none again");
        assertEquals(List.of(first.id(), second.id()), ids(SystemEvents.claim(cutoff, NEXT_BOOT)),
                "a boot that took them and died before telling them leaves them to the next");

        assertTrue(SystemEvents.markDelivered(first.id(), cutoff));

        assertEquals(List.of(second.id()), ids(SystemEvents.claim(cutoff, NEXT_BOOT + 1)));
    }

    @Test
    void anEventFromThisRunsOwnStartIsLeftForTheBootItBelongsTo() {
        var event = recordAt(HANDED_OFF, Kind.RESTART, "main", 42L, null);

        assertEquals(List.of(), SystemEvents.claim(HANDED_OFF, BOOT));
        assertEquals(List.of(event.id()), ids(SystemEvents.claim(HANDED_OFF.plusMillis(1), BOOT)));
    }

    @Test
    void anEventsDeliveryEndsOnceAndASupersededOneNamesTheEventToldInItsPlace() {
        var event = recordAt(HANDED_OFF, Kind.RESTART, null, null, null);
        var older = recordAt(HANDED_OFF.minusSeconds(5), Kind.UPGRADE, null, null, "1.0.40");

        assertTrue(SystemEvents.markDelivered(event.id(), HANDED_OFF.plusSeconds(30)));
        assertFalse(SystemEvents.markDelivered(event.id(), HANDED_OFF.plusSeconds(40)), "it has ended already");
        assertFalse(SystemEvents.markSuperseded(event.id(), older.id(), HANDED_OFF.plusSeconds(40)));
        assertFalse(SystemEvents.markDelivered("no-such-event", HANDED_OFF.plusSeconds(40)));
        assertTrue(SystemEvents.markSuperseded(older.id(), event.id(), HANDED_OFF.plusSeconds(31)));

        assertEquals(List.of(HANDED_OFF.plusSeconds(30) + " superseded by null",
                        HANDED_OFF.plusSeconds(31) + " superseded by " + event.id()),
                SystemEvents.allForTest().stream().map(e -> e.deliveredAt() + " superseded by " + e.supersededBy())
                        .toList());
    }

    @Test
    void theShutdownStampsOnlyTheEventsItsOwnRunRecordedAndNoBootHasTaken() {
        var runStarted = HANDED_OFF;
        var earlierRun = recordAt(runStarted.minusMillis(1), Kind.RESTART, null, null, null);
        var taken = recordAt(runStarted, Kind.UPGRADE, null, null, "1.0.40");
        SystemEvents.claim(runStarted.plusSeconds(1), BOOT);
        var thisRun = recordAt(runStarted.plusSeconds(5), Kind.RESTART, "main", 42L, null);

        SystemEvents.markStopped(runStarted.plusSeconds(7), runStarted);

        assertEquals(List.of(earlierRun.id() + " stopped null", taken.id() + " stopped null",
                        thisRun.id() + " stopped " + runStarted.plusSeconds(7)),
                SystemEvents.allForTest().stream().map(e -> e.id() + " stopped " + e.stoppedAt()).toList());
    }

    @Test
    void jclawsShutdownStampsWhenItStopped() {
        var doJob = new ClassFileImporter().importClasses(ShutdownJob.class).get(ShutdownJob.class).getMethod("doJob");

        // Without it a notice says JClaw went down when the hand-off was asked for, and a stale event reads as fresh.
        assertEquals(List.of("markStopping"), doJob.getMethodReferencesFromSelf().stream()
                .filter(ref -> ref.getTargetOwner().isEquivalentTo(SystemEvents.class))
                .map(ref -> ref.getTarget().getName()).toList());
    }

    @Test
    void aFailedHandOffsEventIsForgotten() {
        var kept = recordAt(HANDED_OFF, Kind.RESTART, null, null, null);
        var failed = recordAt(HANDED_OFF.plusSeconds(1), Kind.COMPACT, null, null, null);

        SystemEvents.forget(failed.id());

        assertEquals(List.of(kept.id()), ids(SystemEvents.allForTest()));
    }

    @Test
    void anUnreadableFileIsDroppedAndLogged() throws IOException {
        Files.createDirectories(SystemEvents.file().getParent());
        Files.writeString(SystemEvents.file(), "not json");

        assertDroppedAndLogged();
    }

    @Test
    void anEventMissingAFieldIsDroppedAndLogged() throws IOException {
        Files.createDirectories(SystemEvents.file().getParent());
        Files.writeString(SystemEvents.file(), "{\"events\":[{\"id\":\"x\",\"kind\":\"restart\"}]}");

        assertDroppedAndLogged();
    }

    @Test
    void anEventOfAKindThisBuildDoesNotKnowIsDroppedAndLogged() throws IOException {
        Files.createDirectories(SystemEvents.file().getParent());
        Files.writeString(SystemEvents.file(),
                "{\"events\":[{\"id\":\"x\",\"kind\":\"reboot\",\"occurredAt\":1}]}");

        assertDroppedAndLogged();
    }

    @Test
    void aHandOffAfterAnUnreadableFileStillRecordsItsEvent() throws IOException {
        Files.createDirectories(SystemEvents.file().getParent());
        Files.writeString(SystemEvents.file(), "not json");

        var event = recordAt(HANDED_OFF, Kind.RESTART, null, null, null);

        assertEquals(List.of(event.id()), ids(SystemEvents.allForTest()));
    }

    @Test
    void twentyEventsAreKeptAndTheOldestDeliveredGoFirstButAnUndeliveredOneNever() {
        var events = IntStream.range(0, 20)
                .mapToObj(i -> recordAt(HANDED_OFF.plus(Duration.ofMinutes(i)), Kind.RESTART, null, null, null))
                .toList();
        var twentyFirst = recordAt(HANDED_OFF.plus(Duration.ofMinutes(20)), Kind.RESTART, null, null, null);

        assertEquals(21, SystemEvents.allForTest().size(), "none is delivered, so none is dropped");

        SystemEvents.markDelivered(events.get(3).id(), HANDED_OFF);
        SystemEvents.markDelivered(events.get(1).id(), HANDED_OFF);
        SystemEvents.markDelivered(events.get(5).id(), HANDED_OFF);
        var twentySecond = recordAt(HANDED_OFF.plus(Duration.ofMinutes(21)), Kind.RESTART, null, null, null);

        var kept = ids(SystemEvents.allForTest());
        assertEquals(20, kept.size());
        assertFalse(kept.contains(events.get(1).id()));
        assertFalse(kept.contains(events.get(3).id()));
        assertTrue(kept.contains(events.get(5).id()), "only as many as the file runs over are dropped");
        assertTrue(kept.containsAll(List.of(events.getFirst().id(), twentyFirst.id(), twentySecond.id())));
    }

    @Test
    void eachKindIsNamedForItsJclawShSubcommand() {
        assertEquals(List.of("restart", "upgrade", "restore", "repair", "compact"),
                List.of(Kind.values()).stream().map(Kind::subcommand).toList());
        assertEquals(Kind.REPAIR, Kind.forSubcommand("repair"));
        assertNull(Kind.forSubcommand("backup"));
    }

    @Test
    void anEventNamesWhoAskedAndWhenJClawWentDown() {
        var operators = new SystemEvent("x", Kind.UPGRADE, HANDED_OFF, null, null, "1.0.40", null, null, List.of(),
                null, null);
        var agents = new SystemEvent("y", Kind.RESTART, HANDED_OFF, "main", 42L, null, HANDED_OFF.plusSeconds(3),
                null, List.of(), null, null);

        assertEquals("the operator", operators.requester());
        assertEquals("agent main", agents.requester());
        assertEquals(HANDED_OFF, operators.wentDownAt(), "a hard stop stamps nothing, so the hand-off's time stands in");
        assertEquals(HANDED_OFF.plusSeconds(3), agents.wentDownAt());
    }

    private static void assertDroppedAndLogged() {
        var claimed = new AtomicReference<List<SystemEvent>>();

        var events = EventLogger.captureForTest(() -> claimed.set(SystemEvents.claim(Instant.MAX, BOOT)));

        assertEquals(List.of(), claimed.get());
        assertFalse(Files.exists(SystemEvents.file()));
        assertEquals(List.of("WARN The record of JClaw's last restart could not be read, so nobody is told JClaw is "
                        + "back"),
                events.stream().filter(e -> "restart".equals(e.category())).map(e -> e.level() + " " + e.message()).toList());
    }

    private static SystemEvent recordAt(Instant at, Kind kind, @Nullable String agent, @Nullable Long conversationId,
                                        @Nullable String detail) {
        try {
            var event = AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC),
                    () -> SystemEvents.record(kind, agent, conversationId, detail));
            assertNotNull(event);
            return event;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> ids(List<SystemEvent> events) {
        return events.stream().map(SystemEvent::id).toList();
    }
}
