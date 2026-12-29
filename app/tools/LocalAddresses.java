package tools;

import agents.DangerousActionGate;
import agents.ToolContext;
import utils.SsrfGuard;

import java.time.Duration;

/**
 * Which calls of {@code web_fetch} and {@code browser} open an address on this machine or the home network (JF-1682):
 * the operator's own, by the operator's ruling of 2026-12-29, with no setting. On a guest's turn such an address stays
 * refused, or whoever can message a bot could read pages on the operator's network.
 */
final class LocalAddresses {

    /** An unanswered lookup is not waited out: the caller then takes the public path, which reports it. */
    private static final Duration LOOKUP_BOUND = Duration.ofSeconds(5);

    private LocalAddresses() {}

    /** Whether this call may open {@code url} as a local address. The turn is asked only about a local one. */
    static boolean mayOpen(String url) {
        return SsrfGuard.opensLocalNetwork(url, LOOKUP_BOUND) && onOperatorsTurn();
    }

    /** False with neither a conversation nor a task fire, since nothing then says who asked. */
    static boolean onOperatorsTurn() {
        var conversationId = ToolContext.conversationId();
        return (conversationId != null || DangerousActionGate.boundFireTaskRunId() != null)
                && !DangerousActionGate.guestTurn(conversationId);
    }
}
