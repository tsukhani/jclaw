# Worktrees

Read this when you create, set up or land a Jira ticket's worktree under `.claude/worktrees/<branch>`. AGENTS.md's Policy holds the rules for creating and landing one; this holds the setup and what stays behind.

- The `post-checkout` hook runs `./jclaw.sh init-worktree`, which seeds the worktree's `certs/.env` with an application secret of its own and leaves a `certs/.env` already there untouched.
- `cd frontend && pnpm install --frozen-lockfile` gives it the `node_modules` the pre-commit hook needs and the `.nuxt` vitest needs (the postinstall runs `nuxi prepare`); without them the hook skips `lint-staged` and every vitest file fails at transform. `--frozen-lockfile` installs exactly what `pnpm-lock.yaml` pins and fails rather than rewrite it, so the worktree keeps the committed lockfile: the effect `CI=true` had through pnpm's CI detection, without telling every other tool it runs in CI. It needs no terminal (5 s in a fresh worktree, 2026-12-22).
- A spec under `_bmad-output/` is gitignored, so it stays in the main checkout and is addressed by absolute path.
- The live instance builds from the main checkout, so a live check waits for the merge.
