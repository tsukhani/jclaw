package services;

import agents.ContextWindowManager;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.ToolCapabilityMemo;
import utils.CircuitBreakers;

import java.util.List;

/** Deletes a provider the operator or main added (JF-1521). Which names may go is the caller's to decide. */
public final class ProviderRemoval {

    private ProviderRemoval() {}

    public sealed interface Outcome {
        record NotConfigured() implements Outcome {}

        /** Nothing was deleted: {@code references} still name the provider. */
        record InUse(List<ProviderModelReferences.Reference> references) implements Outcome {}

        /** {@code clearedChats}: the conversations that had picked one of its models, now on their agent's. */
        record Removed(List<Long> clearedChats) implements Outcome {}
    }

    /** Checked and deleted in one transaction, under the lock every writer of the provider's model list takes. */
    public static Outcome remove(String name) {
        var outcome = ProviderModelLists.locked(name, () -> Tx.inOwnTransaction(() -> removeLocked(name)));
        if (outcome instanceof Outcome.Removed) {
            // Both are keyed by name alone, and a provider created again under it may be another server.
            ToolCapabilityMemo.forget(name);
            CircuitBreakers.remove(LlmResilience.breakerName(name));
            ProviderRegistry.refreshNow();
        }
        return outcome;
    }

    private static Outcome removeLocked(String name) {
        var rows = keysUnder("provider." + name + ".").stream()
                // A row written by hand can name a provider with a dot, and "a" must not take "a.b" with it.
                .filter(key -> key.indexOf('.', "provider.".length() + name.length() + 1) < 0)
                .toList();
        if (rows.isEmpty()) return new Outcome.NotConfigured();
        var references = ProviderModelReferences.findAny(name);
        if (!references.isEmpty()) return new Outcome.InUse(references);
        rows.forEach(ConfigService::deleteWithSideEffects);
        var multiplier = ContextWindowManager.SAFETY_MULTIPLIER_PREFIX + name;
        ConfigService.delete(multiplier);
        keysUnder(multiplier + ".").forEach(ConfigService::delete);
        return new Outcome.Removed(ConversationService.clearModelOverridesOn(name));
    }

    private static List<String> keysUnder(String prefix) {
        return ConfigService.entriesUnder(prefix).stream().map(ConfigService.Entry::key).toList();
    }
}
