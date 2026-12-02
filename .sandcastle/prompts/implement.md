# TASK

Implement ticket {{KEY}}: {{SUMMARY}}

You are on branch `{{SOURCE_BRANCH}}`, created from `main` by the harness that launched you; any story this one depends on is already merged there. AGENTS.md names a ticket's branch and worktree; in this run the harness owns branching, so stay on this branch and commit to it.

# TICKET

{{DESCRIPTION}}

# LESSONS FROM PAST REVIEWS

Rules the reviewer asked for on earlier stories. Follow them.

{{LESSONS}}

# CONTEXT

AGENTS.md is the project guide and is already loaded. AGENTS.md's Topic guides name a guide for each subsystem and when it applies. Before you change anything a guide's trigger names, read that guide: it holds rules AGENTS.md does not. Read the files the ticket names, and their tests, before editing. Upstream sources the ticket refers to can be fetched with `curl`.

Recent history on this branch:

!`git log -n 8 --format='%h %s'`

# FEEDBACK LOOP

- `./jclaw.sh diagnostics` prints compile errors as a JSON array; `[]` means the tree compiles.
- `./gradlew test --rerun --tests ClassA --tests ClassB` runs chosen test classes (about a minute). Never pipe it; afterwards `grep -l -e '<failure' -e '<error' build/test-results/test/TEST-*.xml` names any that failed.
- `./gradlew spotlessApply` after any change that moves imports.
- `./jclaw.sh check --backend-only` runs the wildcard-import, import-order and compile checks the harness runs before the tests.
- Git prints `error: Unable to create '…/packed-refs.lock': Read-only file system` after commits and branch switches. That is expected: the repository's shared metadata is read-only in this sandbox, and the commit or switch still succeeded (`git log -1` shows it).
- Do NOT run the full suite (`./gradlew test` or `play autotest` with no filter, `./jclaw.sh test`, `./jclaw.sh diagnostics --tests`). After you finish, the harness runs the test classes your change reaches, and the rule checks, and hands you any failures; Jenkins runs the full suite once the work is pushed.

# COMMIT

Commit on this branch following AGENTS.md's commit conventions, with the ticket key in the subject. When the ticket asks for a decision to be made or recorded, make it and write it in the commit body as a line starting `Decision:`; the harness records it on the ticket. When the ticket asks you to verify something beyond the tests you commit (a check that a test fails against broken code, a measurement, a command's output), write each check and its result in the commit body: the reviewer and the brief see only the diff and the commit messages, so a check recorded nowhere else counts as not done.

Do not push. Do not call Jira, GitHub or any other tracker. Do not contact anything on `host.docker.internal`.

When the work is committed, output <promise>COMPLETE</promise>.
