package jobs;

import memory.MemoryOwnerNameRewrite;
import models.Agent;
import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Every;
import play.jobs.OnApplicationStart;
import services.AgentService;
import services.Tx;

import java.lang.management.ManagementFactory;
import java.util.List;

/**
 * Names the owner in place of "the user" in each agent's memories once its USER.md carries the name. The
 * bootstrap writes that line during a conversation, so this looks again every half hour rather than once.
 */
@OnApplicationStart(async = true)
@Every("30mn")
@NoTransaction
public class OwnerNameMemoryRewriteJob extends PeriodicJob {

    @Override
    public void doJob() {
        // Tests drive runIn and MemoryOwnerNameRewrite.run directly; the boot pass would race their fixtures.
        if (Play.runningInTestMode()) return;
        runIn(ManagementFactory.getRuntimeMXBean().getInputArguments());
    }

    /**
     * Rewrites every agent's memories, unless {@code jvmArgs} are the AOT cache's training run's: {@code play aot-gen}
     * stops that JVM as soon as it has started, and a stop between a rename's commit and its re-embed leaves the
     * memory with no vector, which nothing restores once its text no longer says "the user" (JF-1329).
     */
    public void runIn(List<String> jvmArgs) {
        if (ServingStartJob.leftToTheRealStart(getClass(), jvmArgs)) return;
        List<Agent> agents = Tx.run(AgentService::listAll);
        for (var agent : agents) MemoryOwnerNameRewrite.run(agent);
    }
}
