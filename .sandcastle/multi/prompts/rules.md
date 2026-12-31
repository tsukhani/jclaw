- You work in a disposable container of a software factory, on a branch it created from `{{BASE_BRANCH}}`. The factory owns branches and landing: stay on this branch and commit to it, whatever the repository's rules say about branches, worktrees, pushing or landing.
- {{GUIDES}}
- Commit as the repository's rules and its recent history do, with the ticket key in the subject. The reviewer sees only the diff and the commit messages, so write in the commit body each decision the ticket asked for, as a line starting `Decision:`, and each check you made beyond the tests you commit, with its result.
- Git prints `error: Unable to create '…/packed-refs.lock': Read-only file system` after commits and branch switches. That is expected: the repository's shared metadata is read-only here, and the commit or switch still succeeded (`git log -1` shows it).
- Do not push. Do not call Jira, GitHub or any other tracker. Do not contact anything on `host.docker.internal`.
- {{HOSTS}}

{{COMMANDS}}
