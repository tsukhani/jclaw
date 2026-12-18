package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.OnApplicationStart;
import services.OpenRouterHosts;
import services.PricingRefreshService;

/**
 * JF-1269: fetch, in the background, the host list of every model stored for a provider reached through OpenRouter, so
 * the first turn after a start is priced at the host that served it. The fetches run on virtual threads of their own,
 * so the start waits on none of them.
 */
@OnApplicationStart(async = true)
@NoTransaction
public class OpenRouterHostsWarmJob extends ServingStartJob {

    @Override
    protected void start() {
        if (Play.runningInTestMode()) return;
        for (var provider : PricingRefreshService.refreshedProviders()) {
            if (OpenRouterHosts.listsHosts(provider)) OpenRouterHosts.warmAll(provider);
        }
    }
}
