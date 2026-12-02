# TASK

The human reviewer sent ticket {{KEY}} ({{SUMMARY}}) back from review. You are on its branch `{{SOURCE_BRANCH}}`, which holds the rejected submission. Address every point of the feedback on this branch. AGENTS.md names a ticket's branch and worktree; in this run the harness owns branching, so stay on this branch and commit to it.

# REVIEWER FEEDBACK

{{FEEDBACK}}

# TICKET

{{DESCRIPTION}}

# LESSONS FROM PAST REVIEWS

Rules the reviewer asked for on earlier stories. Follow them.

{{LESSONS}}

# THE REJECTED SUBMISSION

!`git log main..HEAD --format='%h %s%n%b---'`

AGENTS.md's Topic guides name a guide for each subsystem and when it applies. Before you change anything a guide's trigger names, read that guide: it holds rules AGENTS.md does not.

# FEEDBACK LOOP

- `./jclaw.sh diagnostics` prints compile errors as a JSON array; `[]` means the tree compiles.
- `./gradlew test --rerun --tests ClassA --tests ClassB` runs chosen test classes (about a minute). Never pipe it; afterwards `grep -l -e '<failure' -e '<error' build/test-results/test/TEST-*.xml` names any that failed.
- `./gradlew spotlessApply` after any change that moves imports.
- `./jclaw.sh check --backend-only` runs the wildcard-import, import-order and compile checks the harness runs before the tests.
- Git prints `error: Unable to create '…/packed-refs.lock': Read-only file system` after commits and branch switches. That is expected: the repository's shared metadata is read-only in this sandbox, and the commit or switch still succeeded (`git log -1` shows it).
- Do NOT run the full suite (`./gradlew test` or `play autotest` with no filter, `./jclaw.sh test`, `./jclaw.sh diagnostics --tests`). After you finish, the harness runs the test classes your change reaches, and the rule checks, and hands you any failures; Jenkins runs the full suite once the work is pushed.

# COMMIT

Commit the rework on this branch with the ticket key in the subject, following AGENTS.md's commit conventions. Add commits; do not rewrite or squash the earlier ones. Do not push. Do not call Jira, GitHub or any other tracker. Do not contact anything on `host.docker.internal`.

# LESSON

Last, state the general rule that would have prevented this rejection on any story, not only this one, in one or two sentences inside <lesson>...</lesson>. If the feedback concerns only this story, output <lesson>none</lesson>.

When the work is committed and the lesson is written, output <promise>COMPLETE</promise>.
