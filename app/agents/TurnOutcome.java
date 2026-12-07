package agents;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * How a streamed turn ended (JF-203). Its terminal callback cannot say: {@code onComplete} carries only text, so a
 * yield and an empty reply look alike and a truncated reply looks whole.
 *
 * @param status         how the turn ended
 * @param conversationId the conversation the turn ran in; null when it was not found
 * @param reply          what the turn ended on: the model's saved reply, the queued notice it returned without saving
 *                       a row, or the error reply a turn no reader is attached to saves for its failure; empty when
 *                       it ended on none
 * @param truncated      whether the model's reply was cut off at its output limit
 * @param yieldedRunIds  the subagent runs a yielded turn resumes after
 * @param failure        what ended a {@link Status#FAILED} turn, or the subagent or task kill
 *                       ({@link RunCancelledException}) that ended a {@link Status#STOPPED} one
 * @param stopNotice     whether the stop that ended a {@link Status#STOPPED} turn owes the person on its channel
 *                       {@link AgentRunner#STOP_NOTICE}, which the stop had nowhere to send itself (JF-197b)
 */
public record TurnOutcome(Status status, @Nullable Long conversationId, String reply, boolean truncated,
                          List<Long> yieldedRunIds, @Nullable Exception failure, boolean stopNotice) {

    public enum Status {
        /** The model's reply is saved. */
        REPLIED,
        /** The turn handed off to subagent runs and saved no reply; it resumes once they end. */
        YIELDED,
        /** Another turn holds the conversation, and this message waits in its queue. */
        QUEUED,
        /**
         * A stop, a cancel or a kill ended the turn before its reply was saved, or the turn lost its conversation
         * first, as an inline child does whose parent is stopped.
         */
        STOPPED,
        /** The turn failed. */
        FAILED,
        /** The notice a wake's turn was to read had been withdrawn: its agent read it inline, so the turn ran nothing. */
        WITHDRAWN
    }

    public TurnOutcome {
        yieldedRunIds = List.copyOf(yieldedRunIds);
    }

    /**
     * What the turn's channel is sent: its saved reply, a failure's saved error reply included,
     * {@link AgentRunner#STOP_NOTICE} for a stop that owes it, or nothing, as {@link AgentRunner.RunResult#channelText}.
     */
    public @Nullable String channelText() {
        return switch (status) {
            case REPLIED -> reply;
            case FAILED -> reply.isEmpty() ? null : reply;
            case STOPPED -> stopNotice ? AgentRunner.STOP_NOTICE : null;
            case YIELDED, QUEUED, WITHDRAWN -> null;
        };
    }

    static TurnOutcome replied(@Nullable Long conversationId, String reply, boolean truncated) {
        return new TurnOutcome(Status.REPLIED, conversationId, reply, truncated, List.of(), null, false);
    }

    static TurnOutcome yielded(@Nullable Long conversationId, List<Long> runIds) {
        return new TurnOutcome(Status.YIELDED, conversationId, "", false, runIds, null, false);
    }

    static TurnOutcome queued(@Nullable Long conversationId, String notice) {
        return new TurnOutcome(Status.QUEUED, conversationId, notice, false, List.of(), null, false);
    }

    static TurnOutcome stopped(@Nullable Long conversationId, boolean stopNotice, @Nullable RunCancelledException kill) {
        return new TurnOutcome(Status.STOPPED, conversationId, "", false, List.of(), kill, stopNotice);
    }

    static TurnOutcome failed(@Nullable Long conversationId, Exception failure, String savedReply) {
        return new TurnOutcome(Status.FAILED, conversationId, savedReply, false, List.of(), failure, false);
    }

    static TurnOutcome withdrawn(Long conversationId) {
        return new TurnOutcome(Status.WITHDRAWN, conversationId, "", false, List.of(), null, false);
    }
}
