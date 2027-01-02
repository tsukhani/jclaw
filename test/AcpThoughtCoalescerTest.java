import com.agentclientprotocol.sdk.spec.AcpSchema.AgentMessageChunk;
import com.agentclientprotocol.sdk.spec.AcpSchema.AgentThoughtChunk;
import com.agentclientprotocol.sdk.spec.AcpSchema.TextContent;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCall;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallLocation;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallStatus;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallUpdateNotification;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolKind;
import com.agentclientprotocol.sdk.spec.AcpSchema.UsageUpdate;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import tools.AcpThoughtCoalescer;
import tools.HarnessEvent;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** One transcript step per reasoning block on the ACP path, instead of one per streamed fragment. */
class AcpThoughtCoalescerTest extends UnitTest {

    private static AgentThoughtChunk thought(String s) { return new AgentThoughtChunk(new TextContent(s)); }

    @Test
    void thoughtFragmentsAreHeldUntilTheNextNonThoughtUpdate() {
        var c = new AcpThoughtCoalescer();
        assertEquals(List.of(), c.accept(thought("The")));
        assertEquals(List.of(), c.accept(thought(" user")));
        assertEquals(List.of(), c.accept(thought(" wants files.")));

        var out = c.accept(new AgentMessageChunk(new TextContent("Created")));
        assertEquals(2, out.size(), out.toString());
        assertEquals(HarnessEvent.Kind.THOUGHT, out.getFirst().kind());
        assertEquals("The user wants files.", out.getFirst().text());
        assertEquals(HarnessEvent.Kind.TOKEN, out.get(1).kind());
        assertEquals("Created", out.get(1).text());
    }

    @Test
    void aDroppedBookkeepingUpdateStillClosesTheBlock() {
        var c = new AcpThoughtCoalescer();
        c.accept(thought("plan"));
        var out = c.accept(new UsageUpdate(1L, 2L));
        assertEquals(1, out.size(), "the block is emitted even though usage itself maps to nothing");
        assertEquals("plan", out.getFirst().text());
    }

    @Test
    void aLongBlockIsShownInWholeParagraphsAtMostOncePerInterval() {
        var clock = new AtomicLong();
        var c = new AcpThoughtCoalescer(clock::get);
        long interval = AcpThoughtCoalescer.SHOWN_EVERY.toNanos();

        assertEquals(List.of(), c.accept(thought("First idea.\n\nSecond")));
        clock.set(interval - 1);
        assertEquals(List.of(), c.accept(thought(" idea.\n\nThi")), "still inside the interval");
        clock.set(interval);
        assertEquals(List.of(new HarnessEvent(HarnessEvent.Kind.THOUGHT, "First idea.\n\nSecond idea.", null)),
                c.accept(thought("rd")));

        clock.set(2 * interval - 1);
        assertEquals(List.of(), c.accept(thought(" idea.\n\nFour")), "the interval starts again at each step shown");
        assertEquals(List.of(new HarnessEvent(HarnessEvent.Kind.THOUGHT, "Third idea.\n\nFour", null)), c.flush(),
                "the rest of the block, with nothing shown twice");
    }

    @Test
    void aLongParagraphIsHeldUntilItEnds() {
        var clock = new AtomicLong();
        var c = new AcpThoughtCoalescer(clock::get);
        c.accept(thought("One long"));
        clock.set(10 * AcpThoughtCoalescer.SHOWN_EVERY.toNanos());
        assertEquals(List.of(), c.accept(thought(" paragraph")));
        assertEquals(List.of(new HarnessEvent(HarnessEvent.Kind.THOUGHT, "One long paragraph.", null)),
                c.accept(thought(".\n\n")));
        assertEquals(List.of(), c.flush());
    }

    @Test
    void flushEmitsThePendingBlockOnceAndSkipsBlankReasoning() {
        var c = new AcpThoughtCoalescer();
        assertEquals(List.of(), c.flush(), "nothing buffered → nothing emitted");
        c.accept(thought("  "));
        assertEquals(List.of(), c.flush(), "whitespace-only reasoning is not a step");
        c.accept(thought("tail thought"));
        var out = c.flush();
        assertEquals(1, out.size());
        assertEquals("tail thought", out.getFirst().text());
        assertEquals(List.of(), c.flush(), "a flushed block is not emitted twice");
    }

    @Test
    void aToolCallIsAnnouncedThenReportedWhenItFinishesBehindAnyPendingThought() {
        var c = new AcpThoughtCoalescer();
        var announced = c.accept(new ToolCall(null, "w1", "Preparing file…", null, ToolKind.EDIT, ToolCallStatus.PENDING,
                null, List.of(), null, null, null));
        assertEquals(1, announced.size());
        assertEquals("Preparing file… (pending)", announced.getFirst().text());

        assertEquals(List.of(), c.accept(new ToolCallUpdateNotification(null, "w1", "Write a.txt", null, null, null,
                null, List.of(new ToolCallLocation("/work/a.txt", null)), null, null, null)));
        c.accept(thought("checking the result"));

        var out = c.accept(new ToolCallUpdateNotification(null, "w1", null, null, null, ToolCallStatus.COMPLETED,
                null, null, null, null, null));
        assertEquals(2, out.size(), out.toString());
        assertEquals(HarnessEvent.Kind.THOUGHT, out.getFirst().kind());
        assertEquals(HarnessEvent.Kind.TOOL_CALL, out.get(1).kind());
        assertEquals("Write a.txt: /work/a.txt (completed)", out.get(1).text());
    }

    @Test
    void nonThoughtUpdatesPassThroughUnchangedWhenNothingIsBuffered() {
        var c = new AcpThoughtCoalescer();
        var out = c.accept(new AgentMessageChunk(new TextContent("x")));
        assertEquals(1, out.size());
        assertEquals(HarnessEvent.Kind.TOKEN, out.getFirst().kind());
    }
}
