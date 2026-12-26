package jobs;

import play.Play;
import play.db.jpa.JPA;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.WorkspaceFiles;

/**
 * Adds the owner's Name line to every existing agent's USER.md, and the step that asks for it to
 * its BOOTSTRAP.md, where either is missing. Templates are written only when a workspace is
 * created, so workspaces older than the Name line would otherwise never gain it.
 */
@OnApplicationStart
public class WorkspaceOwnerNameJob extends Job<Void> {

    @Override
    public void doJob() {
        // Tests call addToEveryWorkspace themselves, against workspace-test.
        if (Play.runningInTestMode()) return;
        addToEveryWorkspace();
    }

    public static void addToEveryWorkspace() {
        // A subagent uses its root's workspace. Names, not entities: Hibernate checks every loaded agent before each query.
        for (var name : JPA.em().createQuery("select a.name from Agent a where a.parentAgent is null", String.class)
                .getResultList()) {
            WorkspaceFiles.addOwnerNamePrompts(name);
        }
    }
}
