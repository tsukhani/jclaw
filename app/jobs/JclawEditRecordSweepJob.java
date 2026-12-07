package jobs;

import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.EventLogger;
import tools.JclawEditApprovals;
import tools.JclawEditRecords;
import tools.SubagentSpawnTool;

/**
 * JF-339: a request to edit JClaw's own files waits in memory, so a restart, a crash or a {@code kill -9} drops it with
 * the tool call behind it, and nothing else would move its transcript record out of {@code pending}. Synchronous, so
 * the chat page never draws a wait that cannot end: Play runs it before it serves the first request.
 *
 * <p>In DEV mode Play also runs it at each reload of changed code, though the process did not restart. No request can
 * be waiting then, since JClaw refuses every one in DEV mode before asking (JF-832): a reload finds no pending record,
 * and a DEV start finds only those an earlier production run left, whose requests the restart did drop.
 */
@OnApplicationStart
public class JclawEditRecordSweepJob extends Job<Void> {

    @Override
    public void doJob() {
        int lapsed = JclawEditRecords.lapseAllPendingBut(JclawEditApprovals.liveRecordIds());
        if (lapsed > 0) {
            EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL,
                    "Marked %d request(s) to edit JClaw's own files as lapsed: JClaw restarted before the operator answered"
                    .formatted(lapsed));
        }
    }
}
