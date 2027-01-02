package tools;

import com.agentclientprotocol.sdk.spec.AcpSchema.AgentThoughtChunk;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionUpdate;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCall;
import com.agentclientprotocol.sdk.spec.AcpSchema.ToolCallUpdateNotification;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Folds an ACP harness's reasoning into one {@link HarnessEvent.Kind#THOUGHT} per block. A
 * harness streams {@code agent_thought_chunk} updates a few characters at a time, and
 * mapping each through {@link AcpEventMapper} alone persisted one transcript row and one
 * live event per fragment — 145 rows of "The", " user", " wants" around two tool calls in
 * a trivial run. Thought chunks are buffered here; the first non-thought update (or
 * {@link #flush()} at the end of the turn) emits the buffered block as a single step ahead
 * of that update's own event. A block that goes on longer than {@link #SHOWN_EVERY} is emitted
 * in whole paragraphs on the way, since one can last many minutes and the run looked dead until
 * it ended (JF-1851). A tool call's updates go to an {@link AcpToolCallTracker}, which
 * answers with the call's finishing line. Not thread-safe: callers serialize on the reply accumulator.
 */
public final class AcpThoughtCoalescer {

    /** How long reasoning is held, from its first chunk or its last emitted paragraph. */
    public static final Duration SHOWN_EVERY = Duration.ofSeconds(20);
    private static final String PARAGRAPH_END = "\n\n";

    private final StringBuilder thought = new StringBuilder();
    private final AcpToolCallTracker tools = new AcpToolCallTracker();
    private final LongSupplier nanos;
    private long heldSince;

    public AcpThoughtCoalescer() {
        this(System::nanoTime);
    }

    /** @param nanos the clock {@link #SHOWN_EVERY} is measured on, as {@link System#nanoTime} counts */
    public AcpThoughtCoalescer(LongSupplier nanos) {
        this.nanos = nanos;
    }

    /** The events to dispatch for {@code update}: none while a thought block is still
     *  growing, bar the paragraphs of a long one, else the finished block (if any) followed by
     *  the update's own event (if any). */
    public List<HarnessEvent> accept(SessionUpdate update) {
        if (update instanceof AgentThoughtChunk c) {
            if (thought.isEmpty()) heldSince = nanos.getAsLong();
            thought.append(AcpEventMapper.text(c.content()));
            return finishedParagraphs();
        }
        var out = new ArrayList<HarnessEvent>(2);
        out.addAll(flush());
        if (update instanceof ToolCall call) tools.started(call);
        var ev = update instanceof ToolCallUpdateNotification u ? tools.updated(u) : AcpEventMapper.toHarnessEvent(update);
        if (ev != null) out.add(ev);
        return List.copyOf(out);
    }

    /** The pending thought block as one step, or nothing when no reasoning is buffered. */
    public List<HarnessEvent> flush() {
        return take(thought.length());
    }

    private List<HarnessEvent> finishedParagraphs() {
        if (nanos.getAsLong() - heldSince < SHOWN_EVERY.toNanos()) return List.of();
        int end = thought.lastIndexOf(PARAGRAPH_END);
        if (end < 0) return List.of();
        heldSince = nanos.getAsLong();
        return take(end + PARAGRAPH_END.length());
    }

    private List<HarnessEvent> take(int length) {
        var text = thought.substring(0, length).strip();
        thought.delete(0, length);
        return text.isEmpty() ? List.of() : List.of(new HarnessEvent(HarnessEvent.Kind.THOUGHT, text, null));
    }
}
