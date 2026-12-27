---
description: Judge whether the suite's tests check what they claim, and find critical behavior no test asserts, proving each finding by breaking the code in a scratch worktree. Changes nothing without approval. For a coverage percentage, use /coverage.
argument-hint: "[pathspec ...] [max-loc-per-unit] [--lanes N] [--reviewers N] [--max-output TOKENS]   (default: test frontend/test 2000 --lanes 2 --reviewers 4)"
---

# Test audit

Answer two questions about the tests a pathspec selects. **Does each test check what its name claims?** **Which critical behaviour of the code no test asserts?** The `test-audit` workflow (`.claude/workflows/test-audit.js`) reviews and verifies. This command plans the run, launches it, checks what comes back and presents the verdicts. Use `/usr/bin/git` for every git invocation.

**Arguments:** `$ARGUMENTS`. Empty means every test in `test/` and `frontend/test/`, 2,000 test lines per unit. A pathspec naming test files audits those. A pathspec naming `app/` or `frontend/` code audits the tests that import it, call its routes or name its class, and puts each scoped file no test reaches into a code-only unit, so code with no test is audited too. A bare number sets the unit size; `--lanes N` (1–3) sets how many skeptics run tests at once; `--reviewers N` (1–8) sets how many reviewers read at once; `--max-output TOKENS` caps what the run's agents write. Reject anything else with a clear message.

## What this audit owns

| Concern | Owner |
|---|---|
| A test that passes whatever the code does, asserts loosely, stubs the code under test, is misnamed, duplicates another or checks nothing that matters; critical behaviour no test asserts | **this command** |
| Raising the coverage percentage | `/coverage` |
| Slow test classes | `/test-profile` |
| Playwright specs drifting from the app | `/e2e-audit` |

Flakiness is out of scope: a flaky test is a defect, filed as one.

## How a claim is proven

A reviewer reads each unit's tests in full, then the code they exercise, against AGENTS.md's "Writing tests" rules and Sonar's line coverage for that code. It writes a card for each defect, and each card names a **break**: a small, plausible edit to the production code that a sound test would catch. A skeptic then works in a lane worktree, a detached checkout of the audited commit under `.claude/worktrees/test-audit/`. It runs the unit's tests unbroken, applies each break, runs the tests the card names and reverts. For an untested behaviour, it runs the classes `bin/select-tests.mjs` would pick for that change. The card stands only when every test passed on the break. A duplicate, misnamed or trivial card is judged by reading.

No mutation tool is installed or run, and nothing here becomes a gate: JF-171 lists both as rejected. The breaks are chosen and judged by agents, one per claim.

## Cost and load

Each lane runs one Gradle daemon and one test JVM (`-PtestJvms=1`), so the default 2 lanes keep this laptop well under its 6-JVM limit. A lane's first Java unit compiles the tree from scratch, and later units reuse the build. On 2026-12-11 the whole suite planned as 252 units, 1,236 files and 429,277 lines. Audit an area at a time, as `/code-audit` rolls out by package, and read `stats.outputTokensThisTurn` per unit from the first run before a wide one.

## 1. Plan the units

```bash
node .claude/audit/test-plan.mjs <pathspec ...> <max-loc> > <scratchpad>/test-audit-plan.json
```

The builder lists each test file with the production files it imports and the `conf/routes` actions its URL literals reach, packs them in name order up to the size cap (Java and TypeScript apart), and leaves out the rule checks (ArchUnit and `*ConformanceTest` classes) and any `*Test` class with no test method, which it lists under `excluded`. A named file that would land in no unit fails the plan by name. It refuses a pathspec that selects neither a test nor production code, and one that selects only rule checks.

For a code pathspec, also ask Sonar which scoped files no test runs at all (`mcp__sonarqube__search_files_by_coverage`, `projectKey: "abundent:jclaw"`, `maxCoverage: 1`, keeping the paths in scope). Then state the plan in one line before launching: units (test and code-only), files, lines, files excluded, those zero-coverage files, and the agent ceiling (two per unit).

## 2. Run it

Wait until no full suite or push is running, as AGENTS.md's checks say. Then call the Workflow tool with `scriptPath: ".claude/workflows/test-audit.js"` and `args` set to the plan exactly as the builder printed it, plus:
- `head`: `/usr/bin/git rev-parse HEAD`, the commit the skeptics break;
- `root`: the main checkout, the parent of `/usr/bin/git rev-parse --path-format=absolute --git-common-dir`;
- `logDir`: the session's scratchpad;
- `date`: today, `YYYY-MM-DD`;
- `lanes`, `reviewers` and `maxOutputTokens` when given.

Invoking this command is the opt-in the Workflow tool requires. The workflow refuses a plan whose units do not add up to its totals. If it halts, relaunch with `resumeFromRunId` in the same session, or run `remainingPlan` as `args` in a later one.

## 3. Check before presenting

- **Coverage.** Name every unit in `stats.unitsFailed` and `stats.unitsUnfinished`: an unaudited unit is not clean.
- **Red baselines.** `stats.baselineRed` lists tests that failed on the unbroken commit. That is a failing test at `HEAD`, reported as a defect of its own, and its cards are unproven.
- **The lane worktrees.** Each lane in `lanes` that exists must be clean. A path in `stats.dirtyLanes` holds a break a skeptic left: show its `/usr/bin/git -C <lane> diff`, restore it with `/usr/bin/git -C <lane> checkout -- app frontend`, and never land it. Then `/usr/bin/git worktree remove <lane>` each one, never `--force`.
- **Every confirmed high.** Open the test and the break yourself before presenting it. A card whose test, lines or break does not match the code is corrected or dropped, and the report says which.

## 4. Present the verdicts

Save the result as JSON to `docs/spikes/audits/test-audit-<date>.json` (gitignored, so it outlives the session) and give its path. Then show:

1. One coverage line: scope, units audited of planned, tests reviewed, cards, and how many were confirmed, refuted, unproven and unjudged, plus test runs and output tokens per unit.
2. **Confirmed, by proposal**, most severe first: delete, merge, strengthen, rename, add. Each row gives the test (or the production lines, for add), the claim, the proof (the break and the tests that passed on it, or "by reading"), and the fix.
3. **Unproven**, each with what it still needs: these are leads, not verdicts.
4. The refuted count with the commonest reasons, which says how far the reviewers' cards can be trusted.

Then ask which to apply: everything confirmed, a proposal kind, or named cards.

## 5. Apply what is approved

Work on a ticket's branch and worktree, as AGENTS.md says: one the operator names, or a new Story in the active sprint. Each change is proven the way its card was:
- **strengthen, add:** write the assertion or test, apply the card's break and see the test fail, then revert and see it pass. Say in the commit body that you saw it fail.
- **delete, merge:** run the class or file the test lived in, and its covering test.
- **rename:** run the class or file.

Then run `./jclaw.sh check` and the changed classes in one `./gradlew test --rerun --tests …` start, or the changed vitest files. Commit signed, and land as AGENTS.md lands any worktree.

## Hard rules

- No test or production file changes before the operator approves. Skeptics edit only their lane worktrees, one break at a time, and revert each.
- Never install or run a mutation tool, and never turn this audit into a gate.
- At most 3 lanes, each with one test JVM. Never start one while a full suite runs.
