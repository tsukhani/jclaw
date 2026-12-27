package jobs;

import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import utils.OwnFolders;

/**
 * JF-1611: follows each link to a folder of JClaw's own before any command, MCP server or channel starts, one of which could
 * replace it. After {@link DefaultConfigJob}, since the backup folder is a setting.
 */
@OnApplicationStart(priority = -90)
@NoTransaction
public class OwnFoldersJob extends Job<Void> {

    @Override
    public void doJob() {
        OwnFolders.allAsNamed().forEach(OwnFolders::real);
    }
}
