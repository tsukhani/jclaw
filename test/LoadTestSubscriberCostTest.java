import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.LoadTestRunner;
import services.LoadTestRunner.SegmentBreakdown;
import services.LoadTestRunner.SubscriberCost;

import java.util.List;

/**
 * What delivering frames to a conversation-stream subscriber costs, from one run on each path at the same settings
 * (JF-211): each measure's mean without a subscriber, with one, and the difference.
 */
class LoadTestSubscriberCostTest extends UnitTest {

    private static LoadTestRunner.Result result(long clientTtftMs, long clientDurationMs,
                                                List<SegmentBreakdown> segments) {
        return new LoadTestRunner.Result(LoadTestRunner.Path.TURN, 10, 10, 0, 0, 1_000, 0, 0, 0, 0, clientTtftMs,
                clientDurationMs, 0, 0, 0, 0, 0, 0, null, segments, null, null, 0);
    }

    @Test
    void eachMeasureIsTheSubscriberRunsMeanLessTheBaselines() {
        var withoutSubscriber = result(105, 950, List.of(
                new SegmentBreakdown("queue_wait", 10, 20, 2),
                new SegmentBreakdown("ttft", 10, 1_000, 100),
                new SegmentBreakdown("persist", 10, 60, 6)));
        var withSubscriber = result(109, 948, List.of(
                new SegmentBreakdown("queue_wait", 10, 30, 3),
                new SegmentBreakdown("ttft", 10, 1_010, 101),
                new SegmentBreakdown("persist", 10, 50, 5)));

        assertEquals(List.of(
                new SubscriberCost("client.ttft", 105, 109, 4),
                new SubscriberCost("client.duration", 950, 948, -2),
                new SubscriberCost("server.queue_wait", 2, 3, 1),
                new SubscriberCost("server.ttft", 100, 101, 1),
                new SubscriberCost("server.persist", 6, 5, -1)),
                LoadTestRunner.subscriberCost(withoutSubscriber, withSubscriber));
    }

    @Test
    void aSegmentNeitherRunRecordedIsLeftOutAndOneOnlyOneRecordedIsKept() {
        var withoutSubscriber = result(0, 0, List.of(
                new SegmentBreakdown("route_speculation_hit", 0, 0, 0),
                new SegmentBreakdown("tool_call_tail", 0, 0, 0),
                new SegmentBreakdown("dispatcher_wait", 3, 12, 4)));
        var withSubscriber = result(0, 0, List.of(
                new SegmentBreakdown("route_speculation_hit", 0, 0, 0),
                new SegmentBreakdown("tool_call_tail", 2, 14, 7),
                new SegmentBreakdown("dispatcher_wait", 0, 0, 0)));

        assertEquals(List.of(
                new SubscriberCost("client.ttft", 0, 0, 0),
                new SubscriberCost("client.duration", 0, 0, 0),
                new SubscriberCost("server.tool_call_tail", 0, 7, 7),
                new SubscriberCost("server.dispatcher_wait", 4, 0, -4)),
                LoadTestRunner.subscriberCost(withoutSubscriber, withSubscriber));
    }
}
