package services;

import llm.LlmProvider.LlmException;
import org.jspecify.annotations.Nullable;
import utils.SecretRedactor;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What a load-test turn failed on, as the server saw it (JF-1450). A turn's error frame carries the operator's
 * template, which leaves out the provider's status and reply (JCLAW-730) and reads only "not called" for a turn the
 * provider's open circuit breaker refused, so a run reads the throwable the turn ended on from here instead.
 * {@code agents.TurnBroadcast} records it before the frame goes out, for a conversation a run watches and no other.
 */
public final class LoadTestFailures {

    /**
     * Why a turn failed, and whether it ended on an open circuit breaker's refusal rather than on the provider's own
     * answer: such a turn says nothing about the provider but that earlier calls to it failed.
     */
    record Reason(String text, boolean refused) {}

    private static final ConcurrentHashMap<Long, AtomicReference<@Nullable Throwable>> WATCHED =
            new ConcurrentHashMap<>();

    private LoadTestFailures() {}

    static void watch(long conversationId) {
        WATCHED.put(conversationId, new AtomicReference<>());
    }

    static void unwatch(long conversationId) {
        WATCHED.remove(conversationId);
    }

    /** Keep {@code error} as what the turn in {@code conversationId} failed on, when a run watches it. */
    public static void record(@Nullable Long conversationId, Throwable error) {
        if (conversationId == null) return;
        var slot = WATCHED.get(conversationId);
        if (slot != null) slot.set(error);
    }

    /** What a turn in {@code conversationId} failed on since the last take, or null. */
    static @Nullable Throwable take(long conversationId) {
        var slot = WATCHED.get(conversationId);
        return slot == null ? null : slot.getAndSet(null);
    }

    /**
     * {@code error} as a run reports it: the provider and what it answered, which for an HTTP failure starts with its
     * status ({@code HTTP 500: ...}), that it could not be reached and why, or that its breaker refused the call.
     */
    static Reason reasonOf(Throwable error) {
        var llm = llmException(error);
        if (llm == null) {
            var message = error.getMessage();
            return new Reason("the turn failed: " + quoted(error.getClass().getSimpleName()
                    + (message == null || message.isBlank() ? "" : ": " + message)), false);
        }
        var failure = llm.failure();
        var provider = failure != null ? failure.provider() : "the provider";
        // ManuallyIsolated first: it is a BreakerOpen.
        if (llm instanceof LlmException.ManuallyIsolated) {
            return new Reason(provider + " was not called: it is isolated by hand", true);
        }
        if (llm instanceof LlmException.BreakerOpen) {
            return new Reason(provider + " was not called: its circuit breaker was open", true);
        }
        var unreached = llm instanceof LlmException.Transport transport ? transport.unreachable() : null;
        if (unreached != null) return new Reason(provider + " could not be reached: " + quoted(why(unreached)), false);
        var message = llm.getMessage();
        return new Reason(provider + " failed" + (message == null || message.isBlank() ? "" : ": " + quoted(message)),
                false);
    }

    /** {@code e}'s message, then its cause's where that says more, as OkHttp's "Failed to connect to" leaves why. */
    private static String why(IOException e) {
        var message = Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName());
        var underlying = e.getCause();
        var cause = underlying == null ? null : underlying.getMessage();
        return cause == null || cause.isBlank() || message.contains(cause) ? message : message + ": " + cause;
    }

    /** The provider's message is the sanitized body the log entry carries; masked again, as the log masks it. */
    private static String quoted(String text) {
        return LoadTestTurnClient.quoted(SecretRedactor.redact(text));
    }

    /** Walks the cause chain: the runner may wrap a provider failure before it ends the turn. */
    private static @Nullable LlmException llmException(Throwable error) {
        for (Throwable c = error; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof LlmException llm) return llm;
        }
        return null;
    }
}
