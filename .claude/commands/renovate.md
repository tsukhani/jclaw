---
name: renovate
description: Merge the pending origin/renovate/* dependency bumps into local main one at a time, testing each by ecosystem, after checking what Renovate cannot see (expired version caps, vendored specs). Stops at the local merges; /deploy pushes.
category: Maintenance
tags: [renovate, dependencies, merge, git, frontend, backend, tests]
argument-hint: "[empty | caps | frontend | backend | <branch-substring>]"
---

**Renovate Merge Workflow**

Incorporate the dangling `renovate/*` dependency-bump branches that Renovate pushes to **origin** (Bitbucket) and never merges itself (`renovate.json5`, JF-1492). Merge each into **local `main` one at a time**, and validate each by its ecosystem: **backend** bumps run the full test suite (`./gradlew test --rerun`); **frontend** bumps run the frontend gate (`pnpm test` + `lint` + `typecheck` + `stylelint`). Use `/usr/bin/git` for every git invocation (project convention).

This works on `main` directly — the user wants the bumps *merged with main*, so there is **no worktree**. Stop at the local merge commits; **never push** — pushing is `/deploy`'s job.

**Arguments** — `$ARGUMENTS` may be:
- *(empty)* → every `renovate/*` branch on origin that isn't already merged.
- `frontend` → only branches that touch `frontend/**`.
- `backend` → only branches that touch gradle/Java build files.
- `caps` → run **Phase 0 only**: audit the version caps, the vendored specs and the vulnerability scan, and stop. No branches are merged.
- a substring (e.g. `okhttp`, `nuxt`) → only `renovate/*` branches whose name matches.

Reject anything else with a clear message; do not guess. If no matching renovate branches exist, say so and stop — there's nothing to do.

---

**Phase 0 — Audit what Renovate cannot see (always, unless `$ARGUMENTS` names a substring)**

Three kinds of dependency are invisible to Renovate: a version cap, which suppresses the update it would otherwise propose (0a–0e), a specification jclaw has vendored because there is no artifact to depend on (0f–0g), and a vulnerable library another dependency brings in, which no file here declares (0h). All drift silently.

A version cap suppresses the PR *entirely*, so a cap whose cause has expired is invisible: there is no branch to notice, and the config keeps describing a world that has moved on. Renovate will never tell you. This phase is the only thing that will.

0a. **Enumerate every blocker in `renovate.json5`**, and sort them into the two kinds — they are not the same thing and only the first is in scope here:
   - **Blocking:** `allowedVersions` with an upper bound (`<7`), and any `enabled: false` rule. These stop the PR being opened at all.
   - **Not blocking:** `allowedVersions` with a *lower* bound (`>4.4.5` is a floor — it blocks nothing going forward), `automerge: false`, `prCreation`, `minimumReleaseAge`, and group rules. These only shape *how* an update lands. List them for completeness and move on.

0b. **For each blocking cap, test its lift condition against the installed tree — not against the comment.** The comment records why the cap was added, which is not the same as whether it still applies. Two rules, both learned the hard way:
   - **Check the property, never a proxy for it.** A condition written as a version number ("lift once vue-tsc > 3.3.7") or as an expected release shape ("lift when @nuxt/test-utils ships a major") *will* drift: the first green-lights a release that still carries the breaking call, and the second never fires when the fix arrives in a patch. Restate the condition as something greppable — *is the `typescript/lib/tsc` shim still in `vue-tsc/index.js`?*, *does `peerDependencies.vitest` admit 5?* — and answer that.
   - **Validate the check before believing a negative.** `grep -r` does **not** follow symlinks, and pnpm links every package into `node_modules/.pnpm/`, so a recursive grep over `node_modules/<scope>/` silently returns zero. Use `find <pkg> -name "*.d.ts" -exec grep -l …`, and run it once against a token you know is present. A sweeping "absent" that would imply the library deleted its own API is a broken check, not a finding. The same applies to a registry fetch: a 404 can return valid JSON, so read the status or the raw body before parsing.

0c. **Report the verdict per cap, and say what lifting would cost** — this is the difference between a decision and a guess:
   - **STILL VALID** — name the evidence (`vue-tsc 3.3.11 index.js:73 still has the shim`). No action.
   - **STALE, and lifting is a bump** — the dependency moves and nothing else does. Cheap.
   - **STALE, and lifting is a migration** — calling code has to change too. Name the blast radius (which files, how many call sites) before offering it.
   Then **ask the user which stale caps to act on, and let them decline.** Never lift a cap autonomously: the cap is a decision someone made, and re-taking it is theirs. If the user says yes, remove the cap and do the upgrade **in the same commit** — a lifted cap with no bump behind it is just a hole.

0d. **When a cap is lifted, delete its comment with it, along with any sibling rule that existed only to announce the unblock** (e.g. a `prBodyNotes` rule watching for the release that was supposed to be the signal). Leaving either behind is a changelog in the config; the reasoning goes in the commit message (AGENTS.md §8).

0e. **If a cap's *stated reason* turns out to be wrong** — not merely expired, but never accurate — say so plainly in the report and the commit message. Both caps lifted on 2026-09-21 had mis-specified lift conditions, and that is worth more to the next reader than the bump itself.

0f. **Check the vendored GenAI semantic conventions against upstream.** jclaw owns `services.telemetry.GenAiAttributes` and `GenAiMetrics` because the GenAI conventions moved to a repository that publishes no Java artifact, so there is nothing for Renovate to bump — a key renamed upstream leaves jclaw emitting the old one, silently. This has already happened once: `gen_ai.usage.cache_creation.input_tokens` became `gen_ai.usage.cache_write.input_tokens`.
   - **Source:** `open-telemetry/semantic-conventions-genai`, `model/gen-ai/registry.yaml` for attributes and `model/gen-ai/metrics.yaml` plus `model/gen-ai/token-metrics.yaml` for metrics, on `main`, which the pinned commit tracks: releases began with v0.1.0 (2026-11-21) but trail it and ship no Java artifact. Name the path exactly: other directories (`model/aws-bedrock/`) carry their own `registry.yaml`, and taking the first match reads the wrong file.
   - **Schema:** the files are Weaver `file_format: definition/2`: attributes are a top-level `attributes:` list keyed by `key:`, and metrics a top-level `metrics:` list keyed by `name:` — not under `groups:`, and not `id:` or `metric_name:`. An enum attribute's `type:` nests a `members:` list; it is a string on the wire, not a type mismatch.
   - **Validate before believing a "missing".** Confirm a key you know is present (`gen_ai.request.model`) resolves first. A broken parser reports every key missing, which reads exactly like wholesale drift — and each of the three mistakes above produced a confident false drift report on 2026-09-21.
   - **Compare** every `GenAiAttributes` key by name and type, and every `GenAiMetrics` constant by name and unit (a collector aggregates by both).

0g. **Report drift; don't apply it.** For each difference, say whether it is a rename (same meaning under a new key — read the upstream `brief` to confirm), a removal, or a type or unit change. A wire-name change breaks any dashboard or query keyed on the old name, so the user decides. When they choose to align, change `GenAiAttributes`/`GenAiMetrics` and `GenAiWireNamesTest` together — the pin test fails until both move — and update the pinned commit in `GenAiAttributes`' Javadoc to the one you checked. Rename only the emitted OTel key, never by blind search-and-replace: a provider's response field can share the old spelling. Anthropic's `cache_creation_input_tokens`, which `LlmProvider` reads, is not the OTel attribute and must not change.

0h. **Read the last `JClaw Vulnerabilities` build** (`Jenkinsfile.vulnerabilities`, JF-1622) with the Jenkins MCP's `getBuildLog`. A successful build found nothing; an unstable one lists each package with its version and the `Minimal Fix Version`; a failed one did not read every lockfile, so report that, never "no findings". The build scanned `origin/main`, so drop a finding whose version local `main` has already moved. For each one left:
   - **Find what brings it in:** `./gradlew dependencyInsight --configuration runtimeClasspath --dependency <group:artifact>`, or `cd frontend && pnpm why <package>`. One that no `runtimeClasspath` resolves, or that only a `devDependencies` entry or Nuxt's own build tools bring in, never ships: say so beside it.
   - **A dependency we declare** needs only its bump: merge its `renovate/*` branch below, or raise it by hand where Renovate opened none.
   - **An indirect one with a fix inside the range its parent accepts** gets a minimum version: a line in the `constraints` block of `build.gradle.kts`, with the CVE and the parent in its comment, then the lock rewrite of step 7; or `pnpm update <package>` in `frontend/`. Delete a `constraints` line once the parent asks for that version or a later one.
   - **A fix that crosses a major version, or no fix yet:** report it and name the parent to wait for. Forcing a major on a library that never asked for it can break it at run time.
   - **One that does not affect what JClaw ships** can go into the `osv-scanner.toml` beside its lockfile, only on the operator's yes: by its ID, never by package, so a new flaw in the same package still shows, with the reason and an `effectiveUntil` at most three months ahead. An entry the scan calls unused has expired or matches nothing: ask whether to renew an expired one, and delete one whose flaw is gone.
   Show the list with the change each would take, and make the ones the user picks, before Phase 1 so the suites below test them.

With `$ARGUMENTS` = `caps`, stop here. Otherwise continue to Phase 1; a stale cap and a pending branch are independent, and the run handles both.

---

**Phase 1 — Discover & classify**

1. `/usr/bin/git fetch origin --prune` to refresh the remote branch list and drop deleted ones.
2. List candidates: `/usr/bin/git branch -r --list 'origin/renovate/*'`. Drop any already merged: skip a branch where `/usr/bin/git merge-base --is-ancestor origin/renovate/<b> main` is true (nothing new to bring in). Drop an orphan too: a branch bumping a dependency `main` no longer declares at all. Take the `group:artifact` (or package name) from the line its hunk removes, and `/usr/bin/git grep -nF '<group:artifact>' main -- <file>`; no hit means `main` dropped the declaration on purpose. Bouncy Castle is the case in point: it comes from the play1 fork alone, and the `bcpkix` bump branch Renovate pushed hours before the declaration went would merge as a conflict that the step-7 rule resolves back into the declaration. List an orphan in the plan table and never merge it; Renovate's next weekly run deletes it (`pruneStaleBranches`), since it holds no commit but Renovate's own. Apply the `$ARGUMENTS` filter.
3. **Classify each surviving branch by its changed files** (authoritative — branch names are only a hint): `/usr/bin/git diff --name-only main...origin/renovate/<b>`.
   - Touches any `frontend/**` (typically `frontend/package.json`, `frontend/pnpm-lock.yaml`) → **FRONTEND**.
   - Touches `build.gradle.kts`, `settings.gradle.kts`, `gradle/**`, `*.gradle.kts`, `gradle.properties`, `gradle.lockfile` or `.play-version` → **BACKEND**.
   - Touches `.sandcastle/**` (the AFK factory's `package.json` / `pnpm-lock.yaml`) → **FACTORY**.
   - Touches both → **BOTH** (run both suites).
   - Touches neither code path (e.g. only `.github/**` or a renovate config) → **DOCS/CONFIG** (merge, no suite — note it).
4. Present a **plan table** — branch, ecosystem, what it bumps (read the `package.json` / `build.gradle.kts` hunk to name the dependency + version), already-merged-skips — and get a quick confirmation before any merge.

**Phase 2 — Pre-flight**

5. Confirm the primary tree is on `main` with a **clean working tree** (`/usr/bin/git status -sb`). If dirty, stop and tell the user — don't merge onto uncommitted work.
6. **A live instance does not need stopping — do not ask to.** Gradle's test task, which runs the suite, binds a free port in each of its JVMs, never `:9000`, and writes nothing to `logs/system.out` (measured 2026-12-02). `play autotest`, which it replaced, truncated `logs/system.out` under a live instance, and the build now refuses it (JF-556). Beside a production-mode instance its test JVMs share no file with it (an in-memory database, a port the system picks, per-JVM `tmp/test-*`, `workspace-test/` and Lucene folders, `logs/application-test-<n>.log`, compile output only in `build/classes`), only CPU and memory (read from the config and the fork's `PlayTestSession`, 2026-12-22), so this command may validate the bumps it has just merged onto `main` in the main checkout, where every other backend run uses a worktree. If you need to stop the instance for some *other* reason, confirm with the user first — never stop it autonomously (AGENTS.md).

**Phase 3 — Merge & validate (backend first, then frontend)**

Process **BACKEND** branches first, then **FRONTEND**, then **FACTORY** — backend and frontend are each batch-merged and validated with **one suite run** (dependency bumps within an ecosystem rarely interact; one suite per ecosystem is the cost/confidence sweet spot). The factory is the exception: it is validated before its merge (step 9), because the live factory picks up a merge at once.

7. **Backend: merge all, rewrite the lock, then one suite** —
   - Merge every backend branch in sequence: `/usr/bin/git merge --no-edit origin/renovate/<b>`. On a `build.gradle.kts` version-pin conflict, with both sides still declaring the dependency, resolve toward the renovate bump (take the higher/incoming version) and note it; a conflict where `main` deleted the declaration is an orphan step 2 missed, so `/usr/bin/git merge --abort` and skip it; on a non-trivial code conflict, stop and surface it. For a `.play-version` branch, stop before merging it and ask the operator, or a running fork session, to check out and rebuild the matching tag in `/opt/play1` (its PR note): a JClaw session does no work in the fork, and the policy guard refuses the checkout (AGENTS.md Policy, JF-1358). Merge it once they confirm; after the merge, run `play gradle-sync` and `play pnpm-sync`, which move the Gradle wrapper and the pnpm pin to the fork's, and commit `gradle/wrapper/`, `gradlew` and `gradlew.bat`, and `frontend/package.json` with `frontend/pnpm-lock.yaml`, when they changed them, then run the frontend checks too if the pnpm pin moved.
   - **Then rewrite `gradle.lockfile`, which no Renovate branch updates.** Every resolution must match the lock (JF-176), and Renovate's Gradle manager rewrites it only by running `./gradlew :dependencies --update-locks <deps>`, which it does only when the self-hosted config's `allowedUnsafeExecutions` lists `gradleWrapper`; `Jenkinsfile.renovate` sets none, and its container has no `/opt/play1` for `settings.gradle.kts` anyway. So a merged bump fails resolution (`Dependency version enforced by Dependency Locking`) until:
     ```bash
     ./gradlew dependencies --write-locks > build/relock.log 2>&1
     /usr/bin/git diff gradle.lockfile
     ```
     Leave the rewrite uncommitted for now, and read the diff: expect the bumped modules and what they bring in or drop. A rewrite with nothing bumped reproduced the committed lock byte for byte (2026-11-11), so report any other move before running the suite. A fork bump moves the lock only when the fork starts or stops shipping a library, since the plugin leaves framework/lib's libraries out of the graph.
   - **An `org.openrewrite*` bump** (`bin/openrewrite.init.gradle.kts`) is in no lock, and the suite never loads it: run `bin/openrewrite.sh` on the merge. A file it names is a finding to report; a run that names none and fails did not resolve, so skip the bump.
   - After the rewrite, run `./gradlew test --rerun` **once**, redirected to a file. **Pass** → commit the lock (`/usr/bin/git add gradle.lockfile && /usr/bin/git commit -S -m "chore(deps): rewrite gradle.lockfile after renovate backend merges"`), and all backend bumps are in. **Fail** → bisect by peeling merges off the top (`/usr/bin/git reset --keep HEAD~1`, rewrite the lock again, re-run the suite) until it passes, marking each peeled branch **FAILED/skipped**; with ≤3 branches, peeling newest-first converges in at most N−1 extra runs and only pays that cost on the rare failure. Never guess the culprit without a passing baseline. `--keep`, never `--hard`: other sessions share this checkout, and `--hard` discards their uncommitted edits where `--keep` refuses. Not `git revert` either: a reverted merge still counts the branch's commits as merged, so merging that branch again later brings none of them back.

8. **Frontend: merge all, repair the lockfile, then one gate** — Renovate frontend branches are usually **lockfile-only** (`^x.y.z` ranges in `package.json` already cover minor/patch), so they conflict with each other in sequence:
   - Note `main`'s commit before the first of these merges, `<before>` below. Merge each: `/usr/bin/git merge --no-edit origin/renovate/<b>`, falling back to `/usr/bin/git merge --no-edit -X theirs origin/renovate/<b>` on a `pnpm-lock.yaml` conflict.
   - **After all frontend branches are merged, repair the lockfile; do not rebuild it.** `-X theirs` can leave it naming a version it holds no entry for, and then a plain `pnpm install` fails (`ERR_PNPM_LOCKFILE_MISSING_DEPENDENCY`):
     ```bash
     cd frontend && rm -rf node_modules .nuxt && pnpm install --fix-lockfile
     ```
     On 2026-12-28 this repaired a lockfile six merges had broken with no other version moved, and left a sound one unchanged. (`.nuxt` is cleared too — a stale `.nuxt`/vite cache after a dep bump produces FALSE GREENS.)
   - **Check that only the approved updates moved.** From the repository root:
     ```bash
     /usr/bin/git diff <before> -- frontend/pnpm-lock.yaml | grep -oE "^[-+]  '?@?[^'(: ]+@[0-9][^'(: ]*" | tr -d "' " | sort -u | sort -k1.2 | uniq -u -s 1
     ```
     Expect each updated package, and what it brings in or drops, at its old (`-`) and new (`+`) version. Report any other move before running the gate.
   - **Validate strictly + run the frontend gate** (from `frontend/`):
     ```bash
     pnpm install --frozen-lockfile   # as Jenkins installs; must exit 0
     pnpm test
     pnpm lint
     pnpm typecheck
     pnpm stylelint
     ```
   - **Commit the repaired lockfile**, if the repair changed it, once the gate is green (one suite run for the whole frontend batch, mirroring the backend phase): `/usr/bin/git add frontend/pnpm-lock.yaml && /usr/bin/git commit -S -m "chore(deps): repair pnpm-lock.yaml after renovate frontend merges"`. The `-S` is explicit even though `commit.gpgsign=true` is set globally — it documents the intent here and survives if that config is ever disabled or the run happens on a machine missing it. If the gate fails, report it and let the user decide which bump to drop — don't guess which branch broke the batch.

   **A full rebuild (`rm -rf node_modules .nuxt pnpm-lock.yaml && pnpm install`) needs the user's yes first**, asked for only when the repair fails. It moves every indirect dependency to the newest version its range allows: on 2026-12-28, 96 versions beyond the six updates, 8 of them published that day. Four runs offered the operator both lockfiles, and they chose the merged one each time. If a rebuild is red where the merged lockfile is green, it moved an indirect dependency, not a bump. Look for a test or app import of a package `package.json` does not declare: it resolves to whichever copy pnpm hoists, and re-resolution can swap it. On 2026-10-06 that was `h3`, a peer of `@nuxt/test-utils`; declaring it fixed the rebuild.

9. **Factory: validate in a scratch copy first, merge only after it passes.** `.sandcastle/` is a pnpm project like `frontend/`, but its `package.json` pins exact versions and the factory runs live out of it. The harness polls `main:.sandcastle`. When that tree changes it exits, launchd restarts it, and `run.sh` reinstalls from the new lockfile. So a merge goes live within seconds, not at a later idle restart. On 2026-11-09 a Sandcastle 0.14.0 merge ran live for four minutes before its check failed.
   - **Export:** `/usr/bin/git clone -q <checkout> <scratch>`, a local clone of the checkout's committed `main`, then put the branch's `package.json` in (`/usr/bin/git show origin/renovate/<b>:.sandcastle/package.json > <scratch>/.sandcastle/package.json`); with several factory branches, give it all of their bumps. `check.ts` needs the whole repository and its history, which a `git archive` of a few directories lacks: it scans the SPA's imports in `../frontend` and expects them to reach `docs/user-guide/`, matches its trust-boundary list against `git ls-files` of the repository (JF-295), and its Jira tracker test reads the JF-504 subjects on `main` (JF-505). An archive failed all three on 2026-11-18.
   - **Check:** in `<scratch>/.sandcastle`, `rm -f pnpm-lock.yaml && pnpm install`, then `pnpm install --frozen-lockfile && pnpm run check`.
   - **For an `@ai-hero/sandcastle` bump, also run `pnpm exec tsx sandbox-check.ts` there,** on the current version as well, and `diff` the two outputs. It is the live `.git` lockdown check: it makes no model call, and it creates and deletes `agent/sandbox-check` in the factory clone. A line that flips from `refused` to `WRITABLE` is a lockdown regression. 0.14.0 did exactly that: Sandcastle computes its `.git/worktrees` anchor mounts before `factory.ts`'s wrapper sees them, and the wrapper made only the `.git` mount read-only. Then run `pnpm exec tsx multi/isolation-check.ts`, which passes or fails by itself: it checks the same lockdown, in containers of its own, for the factory that serves several repositories (JF-1755).
   - **A failure the current version shows too is not the bump's.** Report it separately.
   - **Only when every check passes, merge:** `/usr/bin/git merge --no-commit origin/renovate/<b>`, copy the scratch lockfile over `.sandcastle/pnpm-lock.yaml`, and commit, so the one commit the harness restarts on carries the validated lockfile. **Never `-X theirs` here**: two bumps edit adjacent lines of `package.json`, and `-X theirs` takes the incoming side whole, reverting the other bump. On a conflict, set `package.json` to both bumps.
   - **If a check fails, don't merge;** report it for the user to triage.
   - **Never install in the checkout's `.sandcastle/`**: it replaces the `node_modules` the running harness and its esbuild service load from.

**Phase 4 — Report & hand off**

10. Summarize in a table: branch · ecosystem · dependency bumped · merged/skipped · test result. State how far `main` is now ahead of `origin/main` (these merge commits are **local and unpushed**).
11. **Stop here.** Hand off to the user for `/deploy` (the only path that pushes). Do not push, do not run `/deploy` yourself.
12. **Optional cleanup, only if the user asks:** delete the merged remote branches. Renovate runs as a **weekly** Jenkins job (not continuously), so this is safe immediately and they won't bounce back; once `/deploy` lands the bumps on `origin/main`, Renovate won't recreate them. Otherwise `/deploy` deletes them once its push has carried the bumps to `origin/main` (its step 18); failing both, Renovate's next Monday run deletes each merged branch as an orphan: one with no pending update and no commit off `main` (`pruneStaleBranches`, on by default); a newer version of the same dependency reuses the branch instead. The main JClaw pipeline never touches `renovate/*`. This is the one push allowed outside `/deploy` (it touches no commits on `main`). `.githooks/pre-push` skips the suite on a push that only deletes refs, so it needs no bypass:
    ```bash
    /usr/bin/git fetch -q origin --prune
    /usr/bin/git branch -r --list 'origin/renovate/*' | sed 's|^ *origin/||' |
      while read -r b; do /usr/bin/git merge-base --is-ancestor "origin/$b" HEAD && echo "$b"; done |
      xargs -r /usr/bin/git push origin --delete
    ```
    Only branches `HEAD` contains are deleted. The names go one per line into `xargs`, which needs no word-splitting (zsh, which the Bash tool runs, does none) and no zsh array, whose `${(f)…}` Claude Code's safety check cannot parse and refuses; `-r` skips the push when nothing merged.

---

**Hard rules**
- Merge onto `main` directly — never a worktree (the bumps must land on main).
- **Never `git push` or run `/deploy`** as part of this command — stop at the local merge commits. The lone exception is the Phase-4 branch-deletion push, and only when the user explicitly asks for cleanup.
- Never `--no-verify`, `--force`, `JCLAW_SKIP_TESTS=1`, or any other hook/signing bypass.
- After the frontend merges, **repair the lockfile (`pnpm install --fix-lockfile`), never rebuild it** without the user's yes: a rebuild moves versions nobody approved.
- Validate by ecosystem: backend → rewrite `gradle.lockfile`, then `./gradlew test --rerun`; frontend → `pnpm test` + `lint` + `typecheck` + `stylelint` (+ `pnpm install --frozen-lockfile`); factory → `pnpm install --frozen-lockfile` + `pnpm run check`, plus `sandbox-check.ts` diffed against the current version for a Sandcastle bump, in a scratch export **before** the merge, never in the live `.sandcastle/`. A BOTH branch runs both.
- A failing backend bump is undone (`reset --keep HEAD~1`) and skipped, not forced through; a failing frontend batch is reported for the user to triage; a factory bump that fails its scratch checks is never merged.
- **Never lift a version cap without the user choosing it.** Report the verdict and the cost; the decision is theirs. A lift and the upgrade behind it land in one commit, never separately.
- Never apply vendored-spec drift unasked: a renamed wire key breaks whatever keys on the old one. Report it (0g) and let the user choose.
- Never trust a negative from an unvalidated check — a sweeping "absent" across a dependency's whole API is a broken grep (symlinks, `.pnpm/`) far more often than it is a real finding.
