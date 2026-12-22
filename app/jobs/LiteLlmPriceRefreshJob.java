package jobs;

import play.Logger;
import play.jobs.On;
import services.PricingRefreshService;

/**
 * Nightly refresh of model pricing data from each provider's own model list
 * and LiteLLM's community manifest (JCLAW-28 follow-up, JF-1267), and of
 * Ollama Cloud's published prices from ollama.com/pricing when it is
 * configured. Fires at
 * 03:00 server time; the off-peak window keeps the fetches out of
 * operator-active hours and avoids any possible thundering-herd effect on
 * the LiteLLM repo.
 *
 * <p>The job itself is just a thin wrapper around
 * {@link PricingRefreshService#refresh()} — the service does the toggle
 * check, the fetch, and the apply. Splitting them keeps the service
 * testable without scheduling and lets the manual-trigger API endpoint
 * call the same code path.
 *
 * <p>Default behavior (when {@code pricing.refresh.enabled} is unset or
 * false) is for the service to short-circuit. The job still wakes up
 * nightly to check the toggle — cheap, no I/O — so flipping the toggle
 * on doesn't require a JVM restart to take effect on the next cycle.
 *
 * @see PricingRefreshService
 */
@On("0 0 3 * * ?")
public class LiteLlmPriceRefreshJob extends PeriodicJob {

    @Override
    public void doJob() {
        var result = PricingRefreshService.refresh();
        if (result.skipped()) {
            // Toggle is off; nothing to log. The pre-toggle wakeup is
            // intentional — see the class doc — but it's noise to log
            // every night when the operator hasn't opted in.
            return;
        }
        if (!result.warnings().isEmpty()) {
            Logger.warn("LiteLLM nightly refresh completed with %d warning%s: %s",
                    result.warnings().size(),
                    result.warnings().size() == 1 ? "" : "s",
                    String.join("; ", result.warnings()));
        }
        Logger.info("LiteLLM nightly refresh: scanned %d provider%s, updated %d model%s",
                result.providersScanned(),
                result.providersScanned() == 1 ? "" : "s",
                result.modelsUpdated(),
                result.modelsUpdated() == 1 ? "" : "s");
        if (!result.ollamaWarnings().isEmpty()) {
            Logger.warn("Ollama Cloud nightly price read: %s", String.join("; ", result.ollamaWarnings()));
        }
        if (result.ollamaModels() > 0) {
            Logger.info("Ollama Cloud nightly price read: stored %d model price%s", result.ollamaModels(),
                    result.ollamaModels() == 1 ? "" : "s");
        }
    }
}
