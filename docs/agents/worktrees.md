# Worktrees

Read this when you create, set up or land a Jira ticket's worktree under `.claude/worktrees/<branch>`. AGENTS.md's Policy holds the rules for creating and landing one; this holds the setup and what stays behind.

- Story JF-354 in epic JF-198 has the branch `epic/JF-198/story/JF-354` and the worktree `.claude/worktrees/epic/JF-198/story/JF-354`; a bug in no epic has `bug/JF-57`. An epic organizes work and is no work item, and git refuses a branch `epic/<EPIC>` once a ticket's branch sits inside it.
- `EnterWorktree` names its own branch, skips the `post-checkout` hook and branches from `origin/main`: prefer `git worktree add`, and in a worktree `EnterWorktree` made, run `./jclaw.sh init-worktree` and check its base.
- The `post-checkout` hook runs `./jclaw.sh init-worktree`, which seeds the worktree's `certs/.env` with an application secret of its own and leaves a `certs/.env` already there untouched.
- `cd frontend && pnpm install --frozen-lockfile` gives it the `node_modules` the pre-commit hook needs and the `.nuxt` vitest needs (the postinstall runs `nuxi prepare`); without them the hook skips `lint-staged` and every vitest file fails at transform. `--frozen-lockfile` installs exactly what `pnpm-lock.yaml` pins and fails rather than rewrite it, so the worktree keeps the committed lockfile: the effect `CI=true` had through pnpm's CI detection, without telling every other tool it runs in CI. It needs no terminal (5 s in a fresh worktree, 2026-12-22).
- A spec under `_bmad-output/` is gitignored, so it stays in the main checkout and is addressed by absolute path.
- `./jclaw.sh land <branch>` lands it, from the main checkout: it runs the worktree's own `./jclaw.sh check` (`--backend-only` unless the branch changes a frontend input, by the list in `bin/frontend-inputs.mjs`, which the pre-push hook and the factory's gate use too) and `./jclaw.sh check-arch` on the branch's tip, then fast-forwards `main` to that commit. It refuses before any check when the worktree is dirty, the main checkout is not on `main` or `main` is not an ancestor of the tip, keeps each check's output in the worktree's `logs/land-<check>.log`, and records nothing. On a warm tree the checks took 41 s for a backend-only branch and 68 s for one that changes a frontend input (2026-12-27), so give it a background command when a foreground one could time out. Once `main` has moved, it runs `node bin/main-build.mjs landed`, which prints Jenkins' last verdict on `main`, naming the failed tests or open Sonar issues of a red one, and starts the build of the new HEAD without waiting for it (JF-1620). It starts none while a build that shares the lock runs or a release is under way, and the landing stands whatever it prints.
- Once it has landed, comment on the ticket in Jira wiki markup, ending with the checks still open under a fixed heading, which `/deploy` collects with `node bin/jira-release.mjs unverified` (JF-1583):

  ```
  h3. Unverified

  * What was not checked, and how to check it.
  ```

  - One bullet per check, those the ticket's earlier comments leave open included, or `None.` alone when nothing is left. A ticket with no such heading costs `/deploy` a read of all its comments.
  - Name the open ticket that already holds a check, if one does. A check you think needs no follow-up stays a bullet, with your reason: only the operator waives one.
  - To settle a check later, leave the old comment as it is and add one with `h3. Settled`: a bullet that repeats the check's words, then names the evidence, which for a live run is the commit the instance ran and the output saved under `docs/spikes/live-checks/`.
- The live instance builds from the main checkout, so a live check waits for the merge.
- A session started in the main checkout loads a worktree's CLAUDE.md, and the AGENTS.md it imports (~11K tokens), the first time it reads or edits a file there, and keeps it in context for every later call: 110–285K tokens a session on 2026-12-22 (`node bin/session-tokens.mjs`). `claudeMdExcludes` in the main checkout's `.claude/settings.local.json`, listing that checkout's absolute `.claude/worktrees/**/CLAUDE.md`, `**/CLAUDE.local.md` and `**/AGENTS.md`, stops it (seen on 2026-12-22: no load in the next worktree). Keep it in the local settings, never the shared `.claude/settings.json`: a session started inside a worktree reads that file too, and would lose its own instructions.
