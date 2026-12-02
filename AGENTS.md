# AGENTS.md

This file is the canonical, harness-agnostic guide for AI coding agents working in this repository — read by Claude Code, Codex, Cursor, and other coding harnesses. (`CLAUDE.md` points here.)

<!-- bmad:context -->
<!-- Verified 2026-11-13 against 2e9fb891. Managed by bmad-project-context; edits inside this block are replaced on refresh. Keep anything you want preserved outside the markers. -->

## jclaw

AI agent platform on a Play 1.x fork (Java 25, virtual threads) with a Nuxt 4 SPA and seven Python sidecars the JVM spawns. Single-operator by design: one admin, no user entity. The product is JClaw: `ApiController.status` reports the build and the name, the sidebar brand and the Upgrade panel render that name, and neither holds one of its own. Those two values aside, Java, comments and this file say single-operator, never an edition name, and no build of this repo is JClaw Pro. This repo's tickets are Jira JF, and JCLAW holds JClaw Pro's backlog and this repo's older tickets; planning lives in `_bmad-output/`; every rule below carries its reason, or its topic guide does. Terms: a *turn* is one agent invocation, many messages and tool rounds; a *channel* is the origin (web, slack, telegram, whatsapp, voice, app), not a component; a *binding* attaches a channel to an agent; a *harness* is an external ACP coding agent, not this CLI; *Standing Orders* are the workspace files `SystemPromptAssembler` injects.

## Policy

- Never `git push` a commit: `/deploy` is the only push of `main`, run from the main checkout on `main`, never a worktree; the other sanctioned pushes are `/renovate` deleting its merged `renovate/*` branches, and `/release-check` pushing the release commit it makes over `main`'s HEAD to a `candidate/v<version>-rc.<N>` branch on `origin` for Jenkins to test before `/deploy` ships it (JF-441, JF-448, JF-471), which `/deploy` deletes once released. Never `--no-verify`, never force. Stop at the local commit and report the hash.
- A release is one command, `/deploy`, run to its report without a question (JF-466): typing it is the operator's yes for one release, and `/deploy release` their choice of a GitHub Release too (the Jenkins `RELEASE` build once the version is tagged), which an agent never adds. Unless a green candidate already tested a release commit over `main`'s HEAD, it first runs `/release-check`, which makes the signed release commit, version bump and release notes, over `main`'s HEAD without putting it on `main`; Jenkins runs the whole suite and Sonar on that commit, passing only when Sonar shows 0 open issues, while this Mac runs on it the tests Jenkins cannot, the live-browser classes and the macOS paths, so a failure spends no version. `/deploy` then fast-forwards `main` to that very commit, pushes it and tags it. It stops, with nothing more published, only where nothing can safely ship, such as a red check, an unsigned commit or a refused push, and `/release-check` run alone ends by offering both forms. A candidate red only on open Sonar issues is the exception: `/deploy` runs `/sonar` on them, applies its verdicts without asking, and checks again, twice at most. Once tagged, `/deploy` records the version in Jira as the Fix Version of every ticket it ships and moves those in Review to Done, after filing a follow-up for each check their comments leave unverified (JF-462); a ticket merged but not yet released stays in Review, and a spike goes to Done once its research is complete. A commit landing on `main` after the check needs a new one, and no GitHub Release goes out while Sonar shows an open issue: Sonar keeps one result for the project, so a GitHub Release deferred past the next check is judged by that check's analysis of newer code.
- Never run a `./jclaw.sh` subcommand that stops the instance (`restart`, `stop`, `restore`, `repair`, `compact`, `upgrade`, `uninstall`) or clears its admin password (`reset`, which also restarts a Docker container), or kill the server PID, without asking — the instance may be serving live work; a task that mentions a restart is not the approval.
- A JF ticket moves to In Progress when its worktree is made and to Review once its commit is on `main`, and reaches Done only through `bin/jira-release.mjs` (JF-504): `/deploy`'s `done` for a ticket a commit subject names, once a release carries it, and, for one no commit on a branch names, `node bin/jira-release.mjs close <key> "<reason>"` when its work was done, such as a spike, a verification task or an epic whose stories shipped, or `drop <key> "<reason>"` when it delivered nothing, such as a duplicate or a won't-do, which also takes it out of its sprint and clears its points and Fix Version so no sprint counts it as delivered (JF-555). `/release-check` runs `jira-release.mjs audit`, which lists each ticket out of step.
- `bin/policy-guard.mjs`, a PreToolUse hook, enforces the push, hook-skipping, `git stash -u`, instance-stopping and Jira Done rules of this block, and `.githooks/pre-push` enforces the push rule again. Ask the operator before a refused stop or restart, and only on their yes in this conversation rerun it prefixed `JCLAW_OPERATOR_APPROVED=1`.
- Every skill under `skills/` is local and edited normally, those first imported from outside included (`claude-designer`, `powerpoint-pptx`, `humanizer`, `youtube-transcript`, `git`, `frontend-design`, `ffmpeg-video-processing`, `in-depth-research`, `research-paper-writer-pro`): nothing re-imports a skill once it is in, and skills are meant to be adapted to this install. `docs/architecture/` is a snapshot nothing regenerates: correct a wrong fact in place, never expand or restructure it.
- Commit messages and tags are public on the GitHub mirror: no credentials, customer specifics, or unreleased plans.
- Implement every Jira ticket on a branch and in a worktree of its own, so sessions sharing this clone never share an index or a working tree. Name the branch for the ticket's Jira issue type, lowercased, inside the folder of the epic it belongs to: `epic/<EPIC>/<type>/<KEY>`, or `<type>/<KEY>` for a ticket in no epic (`story`, `bug`, `task`). Only the type is lowercased: `<EPIC>` and `<KEY>` stay exactly as Jira writes them, as in `bug/JF-57`. An epic is that folder only, never a branch of its own: it organizes work and is no work item, and git refuses `epic/<EPIC>` once a ticket's branch sits inside it. A sub-task gets no branch or worktree: do its work on its story's branch. The worktree path mirrors the branch: `git worktree add -b <branch> .claude/worktrees/<branch> HEAD` (story JF-354 in epic JF-198: branch `epic/JF-198/story/JF-354`, worktree `.claude/worktrees/epic/JF-198/story/JF-354`), from local `HEAD`, never `origin/main`, which lacks the unpushed commits it builds on. `EnterWorktree` names its own branch, skips the `post-checkout` hook and branches from `origin/main`: prefer `git worktree add`, and in a worktree `EnterWorktree` made, run `./jclaw.sh init-worktree` and check its base. Its setup, and what stays in the main checkout: [worktrees](docs/agents/worktrees.md).
- Land any worktree, a ticket's or one a command such as `/quality`, `/sonar` or `/wcag-audit` made, by rebasing it onto `main`, rerunning the tests the change touches if `main` moved, then `git merge --ff-only <branch>` from the main checkout; if another session's uncommitted edits block the fast-forward, stop and ask. Only once the merge succeeded and `main` equals the branch, `git worktree remove` it and `git branch -d` it, never `-D`, which deletes an unmerged branch when another session has moved `main`. Work with no ticket stays on `main`, and make no other branch unless asked.
- Other sessions share the main checkout: stage only your own hunks there, and never `git stash -u`. A test run on `main` that another session's work fails twice, for a cause you can name, reruns in a temporary detached worktree holding `HEAD` plus only your diff. `/deploy` ships only the commit `/release-check` tested, so other sessions' uncommitted work stays out of a release, and `/release-check` lists it.
- The `jclaw_api` token exists only in the running process and the database keeps only its hash, so a restart mints a new one and there is no plaintext to SELECT. Read-only SELECTs on the live H2 (empty credentials, `AUTO_SERVER`) are fine. Third-party credentials cannot be hashed, so they are stored AES-GCM-encrypted (`enc:v1:`) under a key HKDF derives from `PLAY_SECRET` in `certs/.env` (`utils.CredentialCipher`; which fields: [database maintenance](docs/agents/database-maintenance.md)). A SELECT returns ciphertext, but `certs/.env` opens it, and a data file not yet compacted (`jclaw.sh compact`) or a backup Settings marks Unencrypted still holds plaintext: never copy a value read from any of them into output, commits or tickets.

## Where things are

- Rules with their reasons: the sections below, and the topic guides in `docs/agents/` they link. Settled verdicts before re-proposing work: `docs/spikes/` — gitignored, so it holds only what this clone wrote; earlier verdicts are in git history (`git log -- docs/spikes`; the last tracked set is `git show f93376c5^:docs/spikes/`).
- Every kind of documentation, comments and Javadoc included, is cataloged in `docs/README.md`: what each must agree with, how a docs sweep treats it, and the gates an edit inside a source file runs.
- Config validation lives in `ConfigService.setWithSideEffects` (a non-null return is the 403; `deleteWithSideEffects` refuses no delete); `POST /api/config` writes any non-reserved key, so "not in the UI" is no reason to skip it. Never seed a key another selection already implies.
- The fixed-name agents `main`, `__loadtest__`, `__loadtest_tools__` and `__evaltest__` are provisioned by code — never seed or delete them in tests.
- The harness benchmark (`bench/harness-compare/README.md`) reruns JF-399's turn-time comparison with OpenClaw and Hermes on a test host in one command, and refuses a verdict when a check shows the three were not like for like; run it there, never against the live instance.
- The AFK factory (`.sandcastle/README.md`) works JF stories in the active sprint labelled `afk`, or in an epic labelled `afk`, plus GitHub issues labelled `afk` when `~/.jclaw-factory/github.env` holds a token, unattended and returns each as a local `agent/<KEY>` branch for review; a story or epic labelled `afk-merge` it also merges, signed, into the checkout's `main`, never pushing, and leaves in Review for `/deploy` to close at release (JF-505), and counting a blocker cleared once it is in Review with its work on `main`, not only once it is Done. Everything else it writes, bar the gitignored `.sandcastle/node_modules`, lives in `~/.jclaw-factory`.
- One implementation each, so a fix lands once: `jobs.RetentionDays` (all four cleanup windows), `AttachmentService.toView`/`toViews` (attachment JSON on the SSE frame and the REST read alike), `channels.TelegramInboundTurn` (the webhook and the poller run one turn), `SubagentSpawnArgs.batchChild`, `LocalSidecarDaemon.singleFlight` (every sidecar manager goes through it), `SubagentRegistry.deleteRun` (the single and the bulk run delete), `SubagentRegistry.deleteRunsStartedBy` (in front of every bulk delete of `TaskRun`; `TaskRunDeletionConformanceTest` fails a site that skips it), and `ConfigService.isDispatcherCapKey` on both the set and the delete arm. Grepping `app/` for `Mirrors|Same as|kept in sync|must match` is a weak proxy for duplication: its hits are deliberate cross-references — per-channel wire shapes, validation strings, doc pointers — so read for the twin rather than grep for it.

## Running and verifying

- Backend tests run on Gradle's `test` task, the fork's JUnit Platform runner (PF-230, JF-12), never `play test` (it starts an interactive test server): `./gradlew test --rerun` runs the whole suite in `play1 { testJvms }` JVMs (6, `-PtestJvms=<n>` for one build), one class at a time in each, in about 5½ min (309–326 s over four runs at 6 JVMs, measured 2026-12-02, against 1,028 s for `play autotest` on the same commit). One class, or several in one start: `./gradlew test --rerun --tests <Class> [--tests <Class>]`, about 10 s a start. `--rerun` because Gradle skips a test task whose inputs (`app/`, `test/`, `conf/`, `certs/.env`, the classpath, `JCLAW_PLAYWRIGHT_TEST`) have not changed, and tests also read `jclaw.sh`, `bin/` and the docs. The build refuses `./gradlew playAutotest`, which `play autotest` runs (JF-556): it ran up to 16 classes at once in one JVM, and the tests hold no lock on the process-globals those classes would share. `./jclaw.sh test` runs all five checks to the end and prints a pass/fail summary naming each failed check's `logs/test-*.log`.
- A Jira ticket runs only its own tests: the test classes it wrote or changed and those covering the code it changed, in one `./gradlew test --rerun --tests …` start; its vitest files with `cd frontend && pnpm exec vitest run <file>…`; and `./jclaw.sh check`, which runs no test. The wider runs are `/deploy`'s, so a failure outside those classes surfaces there and is fixed before the push: its pre-push hook runs the classes `bin/select-tests.mjs` picks from the push's dependents (every class for a build or `conf/` change) plus the frontend checks when a frontend input changed, and Jenkins runs the full suite after the push. The release commit a green `/release-check` candidate tested runs only the fast checks and the `bin/` tests, which Jenkins never runs (JF-444, JF-448).
- Before starting tests, wait until both checks print nothing: `pgrep -fl 'gradle-wrapper[.]jar.* (test|playAutotest)( |$)' | grep -v -e --tests -e -Ptests=` (a full suite in any checkout, an older checkout's `playAutotest` included, named by its wrapper path) and `pgrep -fl '[.]githooks/pre-push'` (`/deploy`'s hook, usually a narrowed run; the brackets keep each pattern from matching its own shell). A full suite also waits until `pgrep -fl 'Gradle Test Executor'` prints nothing, any checkout's test JVMs. Not `jcmd -l`, which lists only the JVMs whose perf data it can read: on 2026-11-19 it listed none while a full suite ran. A full suite keeps 6 JVMs busy, so a run started next to it starves: tests with a timeout fail in both runs through no fault in either change, and a red in the hook blocks the push.
- `./jclaw.sh check` runs what fails without running a test (the wildcard-import grep, spotlessCheck, compileJava with NullAway and Error Prone's error-level checks, Ruff over the sidecars, ShellCheck over the shell scripts, ESLint over `bin/` and `frontend/`, Stylelint, the typecheck), 29 s on a warm tree; `--backend-only` leaves the frontend out, and a check whose tool is not installed (`ruff`, `shellcheck`) reports as skipped rather than passed (JF-446). `./jclaw.sh check-arch` runs the 19 ArchUnit and conformance classes alone, about 25 s.
- Test sources are the default package: test seams must be `public`. A test class extends `play.test.UnitTest` or `FunctionalTest`: Gradle's test task runs any other JUnit class too, but as plain JUnit, outside the job Play runs each class in. A test reaches a package-private method by reflection (`SubagentRunEventsTest` into `SubagentRunStore`), so changing such a signature compiles and fails only when that class runs: `git grep -n '"<method>"' -- test` first.
- Never pipe the suite (`| tail` returns tail's exit code); redirect to a file. The run's exit status is the verdict; each class's JUnit XML lands in `build/test-results/test/TEST-<Class>.xml` (a failed one holds a `<failure` or `<error`, and the testsuite line counts them), the HTML report in `build/reports/tests/test/index.html`, and each JVM's log in `logs/application-test-<n>.log`. Never compile while a run is in flight; `pgrep -fl 'Gradle Test Executor|[F]irePhoque'` first. A `compileJava` that printed `UP-TO-DATE` measured nothing: `--rerun-tasks` when the compile is the evidence.
- Gradle's test task runs one class at a time in each JVM, and the JVMs share the checkout's files: a path a test writes ends in the JVM's number, `${play.test.jvm:0}` in a `%test.` value and `utils.TestJvm.number()` in code. Each JVM runs many classes in turn, and what one leaves the next one finds: put back a process-global you change, through its fixture where there is one ([testing](docs/agents/testing.md) lists them); scope shared-table assertions to your own rows, since earlier classes' rows stay in the JVM's database; read a logged event with `EventLogger.captureForTest`, or `captureMatchingForTest` when another thread logs it, not from `event_log`, which an event reaches only when a flush writes its batch; a "seeded row missing" red may be `Fixtures.deleteDatabase` racing an earlier test's in-flight writes, not a regression.
- A test class runs with no transaction it did not open (`%test.play.test.transaction=none`, PF-231), so `save()`, a finder or `JPA.em()` outside one fails. A test seeds and reads through `Tx.run`, which commits when its block returns, so a FunctionalTest's seed rows are in the database before its request; a unit test class whose code under test expects its caller's transaction, as a request or a job holds one, extends `TransactionalUnitTest` instead. There `Tx.run` joins the class's transaction, so a seed that must commit while the test's own writes stay open, or a read its persistence context must not serve, goes through `SeparateTx.run`, which commits on a thread of its own; a test whose thread holds no transaction never hops to another for one (JF-653, [testing](docs/agents/testing.md)). Real HTTP against the test server 401s `password_unset` until `AuthFixture.seedAdminPassword` runs; the loadtest harness adds a warmup turn.
- Frontend: `cd frontend && pnpm test` after edits; `pnpm typecheck` is the TS gate, the LSP's `.vue` import errors are false. After a dependency bump, `rm -rf .nuxt node_modules/.vite && pnpm exec nuxi prepare` before believing a green. In a fresh worktree run `pnpm install` first (its postinstall runs `nuxt prepare`); after a lone `rm -rf .nuxt`, run `pnpm exec nuxi prepare` or every vitest file fails at transform.
- The live-browser test classes run only under `JCLAW_PLAYWRIGHT_TEST`, which only `./jclaw.sh test` sets, so a targeted run comes back green having run none: [browser runtime](docs/agents/browser-runtime.md).
- Pre-push runs `./jclaw.sh check --backend-only` before the suite: `./gradlew spotlessApply` after any import-moving change. A pre-commit `.distignore` warning on a new `app/**.java` or test file is expected — dist ships precompiled — don't edit `.distignore`.
- `compileJava` and `compileTestJava` run javac's doclint reference check, so a Javadoc `{@link}`, `@see`, `@param` or `@throws` in `app/` or `test/` that does not resolve fails the build with `reference not found` (`@param name not found` for a `@param`): link a class the file does not import by its fully qualified name, and after moving a method, fix the links that named its old class.
- Jenkins runs Sonar and coverage but never lint, typecheck or e2e.
- Detect a running instance with `./jclaw.sh status` or `lsof -nP -iTCP:9000 -sTCP:LISTEN`, never `ps | grep` (the ~34 KB classpath in its argv matches almost any pattern) and never bare `lsof -ti :PORT` to kill (it matches the app's own client sockets).

## Writing tests

- Assert the outcome a caller or the operator sees, exactly: `assertEquals` on the returned value, the response body or the rendered text, not "contains", "not null" or "did not throw". `SecretRedactorTest` checked that a secret was gone, and passed against mutants of the mask that ate the rest of the line or stopped short and leaked the tail (JF-17).
- Cover the behaviour, not only the bug in hand: the success path, each failure path (refused, missing, malformed, the upstream down) and both sides of every limit (`n` and `n + 1`, empty and one). `use-bulk-select.test.ts` had three tests for JCLAW-1221 and none showing that cancelling the confirmation deletes nothing.
- A bug fix starts with a test that fails on the unfixed code; say in the commit body that you saw it fail.
- Choose the layer by what the behaviour crosses: pure logic, a `UnitTest`; a route, a controller or the database, a `FunctionalTest`; a composable or component, a vitest file under `frontend/test/` that drives it as a page does (mount, act, assert the request sent and the state shown); a journey across pages, one Playwright spec under `frontend/tests/`.
- Stub only what crosses a process or network boundary (`HttpFactories.runWith`, `registerEndpoint`, a `*ForTest` seam), never the code under test: a test that stubs what it checks passes whatever the code does.
- A path the live instance also uses resolves through a `%test` setting (`grapheval.root` puts it under `tmp/test-graph-eval`), never by moving the real file aside and back: the suite runs beside a live instance, and a write landing in the gap is overwritten by the restore.
- Name a test after the behaviour it pins (`cancellingTheConfirmationDeletesNothing`), so a failure says what broke.

## Conventions that differ from defaults

- Config keys live in the Config DB; document an unseeded key in `conf/application.conf`, and never seed a key whose absence already means "off". List every key the code reads in `services.ConfigKeyCatalog` and move one it stops reading to the catalog's `RETIRED` list, which deletes the row at boot: `/quality` reports any row the catalog does not list as dead (`ConfigKeyCatalogConformanceTest`).
- `git grep -P`, never `-E`, for `\b`, `\d`, `\s` — macOS `git grep -E` drops them silently and matches nothing.
- `jclaw.sh` targets macOS bash 3.2 under `set -euo pipefail`: brace an interpolation before a non-ASCII character, guard a command substitution that can fail (`$(cmd || true)`), use an `EXIT` trap rather than `ERR`.
- New tool names are `<singular_noun>_<verb>` (`conversation_send`, `subagent_spawn`); older names such as `generate_image`, `task_manager` and `exec` predate the rule and keep their names.

## Known pitfalls

- Never `Thread.interrupt()` or `Future.cancel(true)` a thread that touches H2/JPA: the JDK closes the FileChannel and the file DB dies; use a volatile flag. `db.url` opens the file through H2's `retry:` file system, which reopens a channel an interrupt closed (JF-15): that is the net under this rule, not permission to interrupt. Never park many virtual threads on timed waits (JDK-8373224): schedule on a small platform-thread executor and block on an untimed `get()` — `ChannelTest.noRetrySchedulerFutureIsAwaitedWithATimeout` fails a timed wait on a `RetryScheduler` future.
- A job Play schedules (`@Every` or `@On`) extends `jobs.PeriodicJob`, not `Job`: Play still drains HTTP and fires jobs after SIGTERM, when H2's own exit hook can still close the database (the fork closes it after `stop()` since PF-201, except in the cases the `db.url` note in `conf/application.conf` lists), and the base skips a tick from then on and reports one the shutdown cut short in one INFO line (JF-23); `PeriodicJobConformanceTest` fails a scheduled job that extends anything else.
- A new NOT NULL entity column needs `@ColumnDefault` — the ALTER fails on populated rows, and the test DB (`%test.jpa.ddl=create`) never sees it; a release candidate's upgrade rehearsal does (JF-450). Raw-connection DDL must `commit()` explicitly; Hikari runs `autoCommit=false`.
- `Result` is a `RuntimeException`: a render inside `try {…} catch (Exception)` is swallowed into a 500 — assign in the try and render after it, or rethrow with `catch (Result r) { throw r; }` ahead of the broad catch.
- `Model.find().fetch()` is untyped (`<T> List<T>`, `T` inferred): copy elementwise. Fix a lazy N+1 with `@BatchSize`, not a manual IN query. `FunctionalTest` has no PATCH helper.
- Bulk and cascade deletes skip `@PostRemove` and orphan Lucene docs — evict explicitly. A Lucene codec-boundary bump wipes `data/jclaw-lucene/`, which rebuilds itself, rather than adding backward-codecs; verify it through the live search endpoint.
- "Zero call sites" is not dead code: a retention Javadoc, `@SuppressWarnings("unused")` or a reflection test marks a deliberate keep. Every `renameKeyIfPresent` call stays once applied: an install can upgrade straight from any earlier release, and a rename it skipped must still run.
- A worktree branched before a `.play-version` bump fails every Gradle task once `/opt/play1` moves: rebase it onto `main` first.
- H2 2.5.252 can lose the last commit to a hard stop (h2database#4446; JF-493, JF-540). The fix is merged upstream but in no release yet, and JClaw neither patches H2 nor changes its settings for it. Check for an H2 release carrying PR #4448 before H2 or `.play-version` work. Once one ships: put it in the play1 fork's `framework/lib`, bump `.play-version`, `kill -9` a test install 10 s after a write and check the row survived, and drop the H2-defect bullet from the user guide's Settings > Database note, keeping its write-delay bullet (h2database#4479).
- JCLAW acceptance criteria forward-reference helpers and tickets that were never built: verify before designing around them.
- Log anything that can carry a command, a URL or tool arguments through `EventLogger`, never `play.Logger`, which bypasses `SecretRedactor`. When reading `logs/application.log` or `event_log` rows written before the mask, never print an `exec:` or `args:` line.
- `memory.jpa.vector.queryPrefix` and `memory.recall.minCosine` move together. A CSP, if enabled, must allow `'unsafe-inline'` for `script-src`; Nuxt inlines `window.__NUXT__`.
- The installer paths (Playwright Chromium, `uv run`, the JRE download) were audited and accepted on 2026-08-28; do not re-flag them.

<!-- /bmad:context -->

## Setup, commands and hooks

- After every fresh clone, re-clones included, run `./jclaw.sh setup`: it wires `.githooks/`, installs the frontend dependencies the pre-commit hook's `lint-staged` needs, and checks that the `origin` (Bitbucket) and `github` remotes exist. No clone carries `core.hooksPath` (it lives in `.git/config`) or `frontend/node_modules/`, so without it the hooks silently don't fire and `/deploy` fails on the github push.
- `./jclaw.sh e2e` runs the Playwright suite against whichever mode is listening, with `JCLAW_ADMIN_PASSWORD` from `certs/.env`. It is local UAT, not a gate, and needs a live server, so `./jclaw.sh test` leaves it out.
- While an instance runs from the main checkout (`./jclaw.sh status`), run backend tests in a worktree, a temporary detached one for work with no ticket ([worktrees](docs/agents/worktrees.md)): Gradle's test task leaves `logs/system.out` alone, but its JVMs share the checkout's files with the live one.

## Topic guides

Each guide holds one subsystem's rules with their reasons, and only the agent working on that subsystem needs it. The line after each link says when to read it and the rule an agent most often gets wrong without it.

- [Trust](docs/agents/trust.md) — before touching `@AgentAccess`, `RequestPrincipal`, `DangerousActionGate`, inbound `app/channels/` handling, tool-approval grants, persona files, or a URL, host or path a model or page supplies. The agent principal and the channel sender are separate axes; an unbound `ownerInitiated` means guest.
- [Test isolation](docs/agents/testing.md) — before a test flips a process-global, or drives a provider, circuit breaker or inbound fixture. Mint your own provider or server name.
- [Subagents and coding runs](docs/agents/subagents.md) — before touching `SubagentRun`, `SubagentRegistry`, `subagent_spawn`, `AgentRunner.taskFireParent` or `AgentService.delete`. A run has one parent, and its child agent may be the operator's, so never delete one unchecked.
- [Context pipeline](docs/agents/context-pipeline.md) — before touching `CompressionPipeline`, `CompactionGate`, `ContextWindowManager`, `ContentTypeDetector` or a tool's `verbatimResult`. A media rewrite goes after compaction; a SKILL.md stays under 20,000 characters.
- [Logging and retention](docs/agents/logging.md) — before touching `EventLogger.record`, `SecretRedactor` or a cleanup window. A non-positive retention is `DISABLED`, never a window.
- [Browser runtime](docs/agents/browser-runtime.md) — before touching `services.browser` or bumping Playwright. `PlaywrightNode.VERSION` must equal driver-bundle's node.
- [Release signing](docs/agents/release-signing.md) — before touching `bin/sign-release.sh`, `utils.ReleaseSignature`, the installers or the Release stage. Keep `ReleaseSignature` on the JDK alone.
- [Database maintenance](docs/agents/database-maintenance.md) — before touching `H2Maintenance`, `CredentialCopies`, `H2TraceMask`, `CredentialCipher` or a credential column. Keep the first three on the JDK, H2 and Gson, and never let them read the clock.
- [Architecture](docs/agents/architecture.md) — before changing the build files, `.play-version`, `.githooks/` or the JVM options. The Gradle wrapper follows the play1 fork: only `play gradle-sync` moves it.
- [Outbound HTTP](docs/agents/outbound-http.md) — before adding an outbound call or choosing a client. Clients come from `utils.HttpFactories`: a provider-style URL an operator or agent can change takes a `*Guarded()` tier, and a web URL the model browses stays on `SsrfGuard.SAFE_DNS`.
- [Wall clock](docs/agents/wall-clock.md) — before reading the time, freezing it in a test, or forking a thread that must carry a binding. Every wall-clock read goes through `utils.AppClock` (`WallClockDisciplineTest`). A `ScopedValue` binding does not cross an executor, while an `InheritableThreadLocal` does, so a fork for a different sender opts out.
- [Structured concurrency](docs/agents/structured-concurrency.md) — before fanning out work. Use `utils.TaskScope`, never the JDK's preview `StructuredTaskScope`: it interrupts its forks, and as a preview API it would need `java.enablePreview` on the whole application. `TaskScope` never interrupts, so its `close()` waits for every fork, and each wait inside one must end on its own.
- [Telemetry](docs/agents/telemetry.md) — before touching `services.telemetry`, a span or a metric, or adding a thread hop. OTel `Context` is a `ThreadLocal`, so a new hop wraps with `Context.current().wrap`; a test that sets the `otel.*` keys puts them back with `TelemetryDefaults`.
- [Nullness](docs/agents/nullness.md) — when NullAway fails a compile, or a package joins its scope. `@NullMarked` does not inherit, so each subpackage carries its own `package-info.java`; javac stops at 100 errors, so raise `-Xmaxerrs` before measuring.
- [Resource leaks](docs/agents/resource-leaks.md) — before adding an `AutoCloseable` or a Lucene test. Its constructor or factory carries `@MustBeClosed`; a Lucene test whose window fits one method uses `LuceneTestIndex.openLease()`.
- [Capabilities](docs/agents/capabilities.md) — before code spawns a process, resolves a model-supplied path, opens a connection, adds an `/api` route or adds a `*ForTest` seam. `CapabilityRulesTest` and the frozen stores in `archunit_store/` are the allowlists; delete a stale store line by hand.
- [Chrome bridge](docs/agents/chrome-bridge.md) — before touching `ChromeBridge*`, `ChromeControlTool`, `ChromeBridgePolicy` or `chrome-extension/`. The agent drives the operator's signed-in Chrome: policy is judged on the JClaw side, and loopback and LAN stay blocked even for the main agent.
- [Process sandboxing](docs/agents/process-sandboxing.md) — before spawning a process model output can steer, or touching `shell.sandbox` or `subagent.acp.sandbox`. Such a process goes through `tools.HarnessSandbox`, which fails closed: never add a fallback that launches unconfined. The `browser` tool stays outside it by a measured verdict.
- [Sidecars](docs/agents/sidecars.md) — before touching `sidecar/` or a sidecar manager. A new sidecar goes through `LocalSidecarDaemon`, takes an unused literal default port and joins `ShutdownJob`'s list; the spawner store and two conformance tests catch each omission.
- [Property-based tests](docs/agents/property-tests.md) — before writing a property. Call jetCheck through `PropertyInputs.check` with the input in the assertion message; jetCheck never retries a failure, so copy a red property's input into an example test before rerunning it.
- [Evals](docs/agents/evals.md) — before editing `evals/` or running a capture. Suites are edited in place; `--capture` executes tools for real, so run it only against `__evaltest__`.
- [Diagnostics](docs/agents/diagnostics.md) — before driving a repair loop from `./jclaw.sh diagnostics`. `[]` is a clean tree, and exit 2 means the harness failed, not the build.
- [Frontend](docs/agents/frontend-toolchain.md) — before editing `frontend/` or `docs/user-guide/`, or moving the pnpm pin, which follows the play1 fork through `play pnpm-sync`. An API write goes through `useApiMutation().mutate` or `useSaveAttempt().attempt`, never a bare `$fetch`.

## Prerequisites

- JDK 25+ (Zulu recommended).
- `play` in PATH: the fork at github.com/tsukhani/play1.
- Node.js 24.15+ or 26+, enforced by `./jclaw.sh`: Nuxt 4.7's `engines` range above this project's 24 floor, which excludes 25. The dev container and CI ship 26.
- pnpm 12+, installed standalone, never via corepack: [frontend](docs/agents/frontend-toolchain.md).

## graphify

Optional codebase knowledge graph in `graphify-out/`, local to each clone and gitignored. When the user types `/graphify`, use the installed graphify skill or instructions before anything else. It answers structural questions about a symbol you can already name, so get the name with one grep first. After modifying code, run `GRAPHIFY_NO_BACKUP=1 graphify update .`. Which command to use, and its traps: [graphify](docs/agents/graphify.md).

## Behavioral Guidelines

### 1. Communicate Concisely

The user follows the work as it happens, so make each message scannable in seconds:

- Lead with the answer or the action; skip the preamble.
- Break multi-step work into small confirmable steps. Each outcome may change the next, so don't commit to a plan whose inputs the user hasn't seen.
- After each meaningful step, say in a sentence or two what happened, what's next and what is blocked.
- Match length to the question: a one-line ask gets a one-line answer, a refactor gets the diff summary and the next step.
- Offer a longer explanation or a tangent ("want me to expand?") rather than writing it by default.

### 2. Know What Is Verified

Separate what you ran from what you inferred, and say which is which.

- **Claims about external systems need the external system.** How Slack renders an attachment, what a provider's API accepts or whether a client plays a codec are facts about someone else's software; reading docs or reasoning from adjacent behavior is inference. Label it, and never let it reach a commit message or a ticket as fact.
- **A green result you did not scope is not evidence.** A gate can pass because nothing was measured, a test because its fixture avoids the interesting case. Before reporting a pass, check that the thing you care about was exercised.
- **Validate a measurement harness against a known-zero case** (time a no-op, assert on an empty input) before trusting its numbers: plausible nonsense gets believed.
- **A flake is a defect until proven environmental, and "environmental" means naming the mechanism.** "Re-ran and it passed" is not a diagnosis. The known interference cases (a live app on the test port, parallel worktrees) have names; anything else is a real failure.

### 3. Reach For What Exists

Instrumentation, helpers and prior verdicts already in the repo beat improvising:

- Latency: `LatencyStats` / `LatencyTrace`, `/api/metrics/latency`, the `./jclaw.sh loadtest` harness and JProfiler, not a hand-rolled stopwatch.
- A static-analysis finding: check how the same rule was resolved elsewhere in this project. A verdict that contradicts an established one either changes both places or is wrong.
- Test fixtures and helpers: match the existing construction (`AgentService.create`, `Tx.run` for a seed, the probe `setForTest` seams) rather than building a parallel one.

### 4. Comments Carry Reasoning, Not Narration — Tersely

**Never write a comment that restates the code. Default to no comment; when one is warranted, default to one line.** Redundant commenting is the most common defect in agent-written code, and it survives a general instruction to stop, so apply these checks mechanically, not by feel.

**The delete test, on every comment you write:** delete it and re-read the code. If the code still conveys everything the comment did, it stays deleted. A comment survives only by carrying what the code cannot: a reason, a constraint, a measurement or a bug.

**Never write these:**

```java
// Loop through the discovered printers        ← restates the next line
for (var p : printers) { ... }

// Added image types (JCLAW-911)               ← changelog; belongs in the commit message
// Now also deletes the transcode cache        ← narrates your change, not the code
// This is important because...                ← if it needs a paragraph, fix the code
// TODO: could be faster                       ← aspirational; open a ticket or delete it
```

**Write these:**

```java
// Canon rejects text/plain outright — negotiate the format before sending.
// A4 job against a Legal tray reports as spool-area-full, not as a size error.
// JIPP is Kotlin: getStatus() is @NotNull, so a null guard here is dead code.
```

**A comment earns its place only by recording one of:** why the code is this way and not the obvious way (name the ticket, benchmark or bug that decided it); a non-obvious invariant or precondition a caller has to hold; the specific failure a guard prevents; or an external contract the code cannot state itself (wire format, provider quirk, library nullability). A longer comment or a Javadoc block has its own bar: read [comments](docs/agents/comments.md) before writing one.

**Provenance for a change belongs in the commit message, not the code.** "Why this must stay" is a comment; "why I added this" is history. Explaining a fix in the code that fixes it duplicates the commit body and ages into noise within one refactor.

**During refactors, comments move with the logic they explain.** A comment recording why a check exists is often the only surviving record of a bug that was hit, and deleting it as clutter is how the bug comes back.

### 5. Commit Messages Are Public

`/deploy` pushes to both remotes, and the GitHub mirror (`github.com/tsukhani/jclaw`) is public, so commit bodies, tags and release notes are published. Write them factually (what changed, why, what was verified), which is also what makes them useful internally, and keep credentials, customer specifics and unreleased commercial plans out entirely.
