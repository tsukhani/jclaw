# bin/

Developer tooling that is neither Java nor frontend, so it lives outside both build
trees. Nothing here ships in a `play dist` tarball.

| Entry | What it is |
| --- | --- |
| `diagnostics.mjs` | Build and test failures as one JSON array — see below |
| `diagnostics.test.mjs` | Its parser tests: `node --test bin/diagnostics.test.mjs` |
| `select-tests.mjs` | The backend test classes a change can reach, for the pre-push and factory gates — see below |
| `select-tests.test.mjs` | Its tests: `node --test bin/select-tests.test.mjs` |
| `control-plane.mjs` | Finds what in a change loosens the rules agents work under, for `land.mjs` and the factory — see `land.mjs` below |
| `control-plane.test.mjs` | Its tests: `node --test bin/control-plane.test.mjs` |
| `rule-review.mjs` | Has a reviewer judge a change to those rules, for `land.mjs`, whose tests cover it — see `land.mjs` below |
| `policy-guard.mjs` | Enforces AGENTS.md's Policy block for Claude Code, Codex and `.githooks/pre-push` — see below |
| `policy-guard.test.mjs` | Its tests: `node --test bin/policy-guard.test.mjs` |
| `land.mjs` | Lands a ticket's branch on `main`, rerunning its tests on the commit that lands and refusing code changed since its review or a criterion without evidence — see below |
| `land.test.mjs` | Its tests, against scratch repositories with signed commits: `node --test bin/land.test.mjs` |
| `candidate-keep.mjs` | Un-keeps the green `/release-check` candidate builds no release will publish — see below |
| `candidate-keep.test.mjs` | Its tests: `node --test bin/candidate-keep.test.mjs` |
| `candidate-registry.mjs` | Deletes from the Jenkins host's candidate registry the images of builds no longer kept — see below |
| `candidate-registry.test.mjs` | Its tests: `node --test bin/candidate-registry.test.mjs` |
| `candidate-vouch.mjs` | Whether a green `/release-check` candidate build tested a commit, for `.githooks/pre-push` — see below |
| `candidate-vouch.test.mjs` | Its tests, the hook's candidate skip among them: `node --test bin/candidate-vouch.test.mjs` |
| `candidate-builds.mjs` | The green and the kept candidate builds, read from the build records on the Jenkins host, for the Jenkinsfile — see below |
| `candidate-builds.test.mjs` | Its tests: `node --test bin/candidate-builds.test.mjs` |
| `candidate-job.mjs` | Creates or updates the `JClaw-candidate` Jenkins job from the `JClaw` job's config — see below |
| `candidate-job.test.mjs` | Its tests: `node --test bin/candidate-job.test.mjs` |
| `candidate-rc.mjs` | The rc number `/release-check` names its next candidate branch with — see below |
| `candidate-rc.test.mjs` | Its tests: `node --test bin/candidate-rc.test.mjs` |
| `test-class-times.mjs` | How each backend test class's time in a release's candidate compares with earlier releases', for `/deploy`, and the slowest classes, for `/test-profile` — see below |
| `test-class-times.test.mjs` | Its tests, against a stub Jenkins: `node --test bin/test-class-times.test.mjs` |
| `flaky-report.mjs` | The tests that failed in one candidate build and passed in another with no change that reaches them, and a Bug summary for each that did so twice — see below |
| `flaky-report.test.mjs`, `flaky-report.fixture.json` | Its tests, and the test results of six recorded candidates they read: `node --test bin/flaky-report.test.mjs` |
| `jenkins-results.mjs` | The one reader of a Jenkins job's builds and test results, for the scripts that judge them — see below |
| `jenkins-results.test.mjs` | Its tests: `node --test bin/jenkins-results.test.mjs` |
| `jenkins-stub.mjs` | The local Jenkins those scripts' tests read instead of the real one |
| `test-profile.mjs` | Where named or slow test classes spend their CPU, from async-profiler in one test JVM, for `/test-profile` — see below |
| `test-profile.test.mjs` | Its tests, its refusals among them: `node --test bin/test-profile.test.mjs` |
| `session-tokens.mjs` | Where a Claude Code session's tokens went, read from its transcript, for `/agent-setup-audit` and `/session-retro` — see below |
| `session-tokens.test.mjs` | Its tests: `node --test bin/session-tokens.test.mjs` |
| `jira-release.mjs` | Records a release in Jira for `/deploy`: the tickets it ships, the release as their Fix Version, Done; closes a ticket no commit names, audits which are out of step, and gives tickets their story points — see below |
| `jira-release.test.mjs` | Its tests: `node --test bin/jira-release.test.mjs` |
| `playwright-chromium.mjs` | Whether the Chromium build the Java Playwright pins is installed, for `./jclaw.sh test`'s live-browser gate — see below |
| `playwright-chromium.test.mjs` | Its tests, the gate's lines among them: `node --test bin/playwright-chromium.test.mjs` |
| `ghcr-prune.mjs` | Deletes the GHCR package versions no listed Release needs, in a release build's cleanup — see below |
| `ghcr-prune.test.mjs` | Its tests: `node --test bin/ghcr-prune.test.mjs` |
| `retired-release-files.mjs` | Writes `conf/retired-release-files.tsv`, what releases up to v1.0.23 shipped at paths this tree no longer ships — see below |
| `retired-release-files.test.mjs` | Its tests, a stale table among them: `node --test bin/retired-release-files.test.mjs` |
| `secret-scan-range.mjs` | The lines a pattern matches that the commits since the last release added, and those commits' messages, for `/secret-scan` — see below |
| `secret-scan-range.test.mjs` | Its tests, a pattern the release matched nothing for among them: `node --test bin/secret-scan-range.test.mjs` |
| `third-party-outside-bundle.mjs` | Writes `gradle/third-party-outside-bundle.json`, the licenses of what an install puts in place outside the release bundle — see below |
| `third-party-outside-bundle.test.mjs` | Its tests, the committed inventory's checks among them: `node --test bin/third-party-outside-bundle.test.mjs` |
| `transcription-smoke.mjs` | Transcribes a speech clip with the transcription worker, provisioned as a sidecar provisions it, for the candidate pipeline — see below |
| `transcription-smoke.test.mjs`, `fixtures/speech-smoke.wav` | Its tests, against a stand-in worker, and the clip the pipeline transcribes: `node --test bin/transcription-smoke.test.mjs` |
| `eslint.config.mjs` | ESLint's recommended rules for these scripts, which `./jclaw.sh check` runs; it loads ESLint from `frontend/`'s dependencies |
| `coverage-blend.mjs` | SonarQube-style blended coverage from `jacoco.xml` + `lcov.info` |
| `llms-full.mjs` | Writes the gitignored `docs/user-guide/llms-full.txt`, the guide's `llms.txt` followed by every page it lists: `node bin/llms-full.mjs`. Tested in `frontend/test/llms-txt.test.ts` |
| `jacocoagent.jar`, `jacococli.jar` | JaCoCo, invoked by the coverage workflow |
| `sign-release.sh` | Signs `SHA256SUMS` and `IMAGE_DIGEST` in the Release stage |
| `upgrade-rehearsal.sh` | A candidate's upgrade rehearsals: the last release, seeded, upgraded to the candidate's bundle, and with `--large` the oldest release GitHub still lists, holding 400,000 messages (`upgrade-rehearsal-seed.sql`) — see below |
| `upgrade-rehearsal.test.mjs` | Its tests, of how it installs the release, up to the release's first start: `node --test bin/upgrade-rehearsal.test.mjs` |
| `verify-debug-stripped.sh` | Fails the Package stage when a shipped zip's classes keep a LocalVariableTable |

## diagnostics.mjs

```bash
./jclaw.sh diagnostics                        # compile errors, on stdout
./jclaw.sh diagnostics --tests                # also run ./gradlew test (~6 min)
./jclaw.sh diagnostics --tests --out d.json   # write the document to a file
./jclaw.sh diagnostics --tests --select main  # run only the classes select-tests.mjs picks for main...HEAD
```

`./jclaw.sh diagnostics` is the wrapper; `node bin/diagnostics.mjs` is the same thing
without the toolchain checks. Both emit one JSON document: an array of records.

The command parses, it does not add builds. It runs `./gradlew compileTestJava` — with
`--tests`, `./gradlew test --rerun` as well, on the fork's JUnit Platform runner — and
reads javac's output plus the JUnit XML reports Gradle writes to
`build/test-results/test/`. Parsing ~1,000 reports costs a few milliseconds against a
compile measured in seconds and a suite measured in minutes.

### Record schema

```json
{
  "kind": "compile",
  "file": "app/utils/HttpFactories.java",
  "line": 42,
  "message": "cannot find symbol — symbol: method newClient() — location: class HttpFactories",
  "fix": "'HttpFactories.general()'"
}
```

| Field | Type | Meaning |
| --- | --- | --- |
| `kind` | `"compile"` \| `"test"` \| `"arch"` | Which of the three sources reported it |
| `file` | string \| null | Repo-relative path (arch: may be bare) |
| `line` | number \| null | 1-based line in that file |
| `message` | string | What is wrong, self-contained |
| `fix` | string | Present only when the compiler suggested one |

`file` and `line` are null only when the source could not name a location — an ArchUnit
site with no line number, a failure whose stack trace never passed through the test's
own source file. A consumer must handle null rather than assume a location.

### Kinds

- **`compile`** — a javac error, from the Gradle compile of `app/` and `test/`. Warnings
  are not reported: a tree that compiles must produce an empty array, and that contract
  is worth nothing if a green build fails it. `fix` carries Error Prone's
  `Did you mean …?` suggestion when there is one.
- **`test`** — a `<failure>` or `<error>` in a `build/test-results/test/TEST-*.xml`
  report. `file` and `line` are the test's own frame in the stack trace, the line that
  failed, not the suite's declaration or the assertion library's. `message` is
  prefixed with `Suite.testName()` so a record identifies the test to re-run on its own.
- **`arch`** — one violated site from an ArchUnit rule. A single failing ArchUnit
  assertion names every offending class, so it expands into one record per site rather
  than one record per test; `file` is the offending source, not `ArchitectureTest.java`,
  and `message` carries the rule (including its `because` clause) alongside the site.

### Contracts worth relying on

- **A clean tree prints `[]`, never nothing.** Empty output means the command did not
  run; an empty array means it ran and found nothing.
- **Without `--tests`, `build/test-results/test/` is not read at all.** Those reports belong to
  whenever the suite last ran; presenting them as current findings is exactly the
  plausible nonsense this command exists to avoid. `--tests` deletes them before running
  the suite so a class deleted since the last run cannot be reported as still failing.
- **A tree that does not compile skips the suite** and reports only compile records —
  the reports on disk would describe the previous build.
- **Human output goes to stderr.** With `--out`, stdout stays empty.

### Exit codes

| Code | Meaning |
| --- | --- |
| 0 | Nothing to report; the document is `[]` |
| 1 | At least one diagnostic; the document lists them |
| 2 | The harness itself failed — no document was produced |

Exit 2 covers the case a green-looking empty array would otherwise hide: a build that
failed without javac printing a diagnostic (a Gradle configuration error, a missing
framework), or a suite that failed with no report recording a failure. The underlying
output is echoed to stderr so the cause is visible.

## select-tests.mjs

```bash
node bin/select-tests.mjs                          # origin/main...HEAD, the class list on stdout
node bin/select-tests.mjs --base main --json       # the selection with a reason for each class
JCLAW_TEST_BACKEND="$(node bin/select-tests.mjs)" JCLAW_TEST_FRONTEND=0 ./jclaw.sh test   # run a class list (ALL and NONE map to all and none, as .githooks/pre-push does)
```

It needs compiled classes (`./gradlew compileJava compileTestJava`): it reads the class graph with `jdeps`, which
takes about a second. By default jdeps leaves out what a class uses of its own package, so a changed fixture does not
select the tests that use it (JF-1503). It prints one of three things:

- **`NONE`**: nothing in the change reaches a backend test, as with a frontend or docs file no test names, or an
  `application.conf` edit to the version line or comments only.
- **`ALL`**: the change touches something no class graph can follow: `conf/` other than `application.conf`, the
  build files, `.play-version`, `lib/`, or a non-Java file under `app/`.
- **A comma-separated class list**, each one a `--tests` of `./gradlew test`, as `./jclaw.sh test` passes it, made
  of:
  - every test class within `--depth` hops (default 2) above a changed `app/` or `test/` class;
  - for a changed controller, the tests that call its `conf/routes` paths over HTTP;
  - for any other changed file, `frontend/`, `docs/` and `.sandcastle/` ones included, the tests whose source
    names it;
  - the rule checks: `ArchitectureTest`, `CapabilityRulesTest`, `WallClockDisciplineTest` and every
    `*ConformanceTest`.

A deleted class selects nothing by itself, because the compile catches whatever still referred to it. The full
suite is Jenkins' job: anything further than the selected depth is caught there.

Every consumer runs the list on Gradle's `test` task, the fork's JUnit Platform runner (PF-230, JF-12), as
`./gradlew test --rerun --tests <Class> …` in `play1 { testJvms }` JVMs: the pre-push hook through
`./jclaw.sh test`, `diagnostics.mjs --select`, and the factory's gate, as Jenkins runs the whole suite, there in 12 JVMs.

`--rules` prints the rule checks alone, for `./jclaw.sh check-arch`, and needs no compiled classes.

Exit 0 printed a selection; exit 2 means there were no compiled classes, or git or jdeps failed.

## playwright-chromium.mjs

```bash
node bin/playwright-chromium.mjs   # Playwright 1.66.0's Chromium 1259 is installed in ~/Library/Caches/ms-playwright
```

`./jclaw.sh test` turns the live-browser tests on only when this exits 0 (JF-452). The pinned revisions come from
`driver/package/browsers.json` in the Playwright `driver` jar of the version `gradle.lockfile` resolves, read from the
Gradle cache (`GRADLE_USER_HOME`, else `~/.gradle`) with `unzip`. The build is installed when `chromium`,
`chromium_headless_shell` and `ffmpeg` each hold `INSTALLATION_COMPLETE` at those revisions under
`PLAYWRIGHT_BROWSERS_PATH`, else Playwright's macOS or Linux cache: `BrowserSetup.chromiumInstalledAt`'s rule, by
which the browser tool decides whether to install. Another revision does not count, since only the pinned one
launches.

It prints one line. Exit 0 means the build is installed. Exit 1 means it is not, and the line names the cache's
complete headless-shell revisions, if any; `./gradlew playwrightInstall` installs it. Exit 2 means it cannot tell:
no lockfile, no driver line, the jar not yet in the Gradle cache, `unzip` failing, a `browsers.json` that pins no
Chromium, or `PLAYWRIGHT_BROWSERS_PATH=0`. Anything but 0 leaves the live-browser tests skipped.

## ghcr-prune.mjs

```bash
node bin/ghcr-prune.mjs          # name what it would delete, and delete nothing
node bin/ghcr-prune.mjs --apply  # delete it, as the Cleanup Old Releases stage does
```

Images follow the Releases. It keeps the index of every listed Release and of `latest`, with their platform manifests, and
deletes every other package version of `ghcr.io/tsukhani/jclaw`, so each listed `IMAGE_DIGEST` stays pullable. The stage
prunes Releases first, so this sees the ones that survive.

A package version is one manifest, not one image: a multi-arch image is an index plus an untagged version per platform.
Keeping five versions kept two images, which left three of five Releases with a signed digest that returned 404.

It reads everything and decides before it deletes anything, so a failed lookup deletes nothing. With no Release listed it
refuses, because nothing then says what to keep. A Release whose image is already gone is named and skipped.

| Code | Meaning |
| --- | --- |
| 0 | Finished, or nothing to delete |
| 1 | Refused or stopped, and the reason is printed. A failed delete stops the run, and earlier deletions stand |

## candidate-keep.mjs

```bash
node bin/candidate-keep.mjs --keep <full sha>   # un-keep every kept candidate build but this commit's
node bin/candidate-keep.mjs --drop <full sha>   # un-keep this commit's candidate build alone
```

A green candidate build keeps itself (`currentBuild.keepLog`), because a GitHub Release of its version publishes its
archived zips and its image, and the job otherwise keeps only the last 5 builds' files (JF-449). `/deploy` runs
`--keep` with the release commit once both pushes succeeded, since every other candidate is then superseded, and
`--drop` once the release's GitHub Release is published. By then that RELEASE build has deleted the candidate's zips
and its registry image, now on the release and in GHCR, so `--drop` hands only the build's record (its log, test
results and sums) to the job's retention (JF-465); `/release-check` runs `--drop` for a green candidate whose
check failed on the Mac. Every build of the `JClaw-candidate` job is a candidate, and its commit is the full sha in
the `tested <sha>` its success writes. Builds of `JClaw` from before JF-453 gave candidates that job count only when
also named `candidate <first 12 of sha>`, since push builds there write the same record (`candidate-vouch.mjs`'s
`testedCommit`, JF-465).

It reads Jenkins' URL and header as `candidate-vouch.mjs` does, and posts each `toggleLogKeep` with the crumb and
session that `candidate-vouch.mjs`'s `postHeaders` gets. Jenkins only toggles, so it toggles only builds it has just
listed as kept. Exit 0 named each build it un-kept, or said there was none; exit 2 means a malformed argument, a
config without the server, a refusal (the builds named before it stay un-kept) or a Jenkins that is down.

## candidate-registry.mjs

```bash
node bin/candidate-registry.mjs prune --keep <short sha>[,<short sha>…]   # as the Cleanup Old Releases stage runs it
```

A candidate's image waits in `jclaw-candidate-registry`, a `registry:3` container on the Jenkins host bound to
`127.0.0.1:5000`, so nothing off the host can pull an unreleased image and it uses no GHCR storage. The Release stage
copies it to GHCR by digest. The Cleanup stage names the kept candidate builds, less the one it has just published
(`kept --except`), and this deletes every other tag's manifest, by the digest the registry gives for it; the registry's `garbage-collect` then frees the layers nothing
tags. `JCLAW_CANDIDATE_REGISTRY` points it at another registry. Exit 0 deleted each doomed image or found none,
including a registry that never took a candidate; exit 1 means a malformed argument, or a request the registry
refused or never answered, and stops the run.

## candidate-vouch.mjs

```bash
node bin/candidate-vouch.mjs <full sha>   # prints the vouching build, such as #1418
```

The pre-push hook asks it about the commit `/deploy` pushes to `main`, which is the release commit `/release-check`
made and its candidate build tested (JF-444, JF-448). A finished, successful build of the `JClaw-candidate` job vouches when its
description reads `tested <sha>`, the record a candidate build writes; its name, such as `v1.0.22-rc.2`, is only a
label (JF-465). A push build of the same commit does not count, since it may itself have skipped its tests on a candidate's
word, and neither does a candidate of the commit's parent: the shipped commit is the one tested. When a build
vouches, the hook runs only what Jenkins never runs, `./jclaw.sh check` (with the frontend gates when a frontend
input changed) and the `bin/` tests (when a `bin/` file changed), and skips the backend classes and the frontend
tests the candidate ran.

It asks Jenkins with the Authorization header and URL of the `jenkins` MCP server in `~/.claude.json`
(`JCLAW_CLAUDE_JSON` names another file), so it needs no secret of its own, and gives up after 10 seconds. Exit 0 printed the build; exit
1 means no green candidate build tested the commit; exit 2 means it could not ask, for a sha that is not a full one,
a config without the server, a refusal or a Jenkins that is down. Anything but 0 runs every test as before.

## candidate-builds.mjs

```bash
node bin/candidate-builds.mjs green <full sha>   # prints "JClaw-candidate 3": the green candidate build of the commit
node bin/candidate-builds.mjs kept               # prints the kept candidates' first 12 of sha, comma-separated
node bin/candidate-builds.mjs kept --except <full sha>   # the same, less that commit's candidate
```

Candidates build in `JClaw-candidate` (JF-453), and the Jenkinsfile's sandbox cannot walk another job's builds, so
the `JClaw` job's builds read these records on the host they share. Setup asks `green` whether a candidate tested the
pushed commit, and skips Test and Sonar if one did. The Release stage asks it for the build whose archived zips it
publishes. Cleanup asks `kept --except` the published commit which candidates' images the registry keeps. It reads each
`$JENKINS_HOME/jobs/<job>/builds/<n>/build.xml`, newest first, in `JClaw-candidate` and then in `JClaw`, which built the
candidates before JF-453. It takes a record's own `result`, `description`, `displayName` and `keepLog`, never the
descriptions its parameters nest, and judges `green` by `candidate-vouch.mjs`'s rule.

Exit 0 printed the answer; `green` exits 1 when no green candidate tested the commit. Exit 2 means a malformed
argument, no `JENKINS_HOME`, or no job's builds to list. `kept` then answers nothing rather than an empty list, which
would prune every candidate image.

## candidate-job.mjs

```bash
node bin/candidate-job.mjs           # says what it would create or update, and writes nothing
node bin/candidate-job.mjs --apply   # creates JClaw-candidate, or updates it when it exists
```

`JClaw-candidate` is the `JClaw` job's pipeline, with four changes:
- no Bitbucket webhook trigger;
- its definition checks out `refs/heads/${CANDIDATE_BRANCH}`;
- a `CANDIDATE_BRANCH` parameter, declared before the first build expands it;
- its own description.

So a candidate build runs the release commit's own Jenkinsfile, with no replay. The Bitbucket plugin posts the
build's status on that commit, under `refs/heads/candidate/v<version>-rc.<N>`, and the build takes that label as its
name (JF-471). The plugin posts on the commit its SCM checked
out. `JClaw`'s webhook builds only when polling, against the checkouts of its last successful build, finds a change.
A candidate checked out in `JClaw` would therefore put its result on `main`'s head, and a candidate checked out there
without `main` would leave `/deploy`'s push with no build (JF-453). Rerun with `--apply` after a change to `JClaw`'s
SCM or parameters. It refuses a config of any other shape rather than guess. It reads Jenkins' URL and header as
`candidate-vouch.mjs` does. Exit 0 said what it did or would do; exit 2 means a malformed argument, a config without
the server, a refusal, or a `JClaw` config of another shape.

## candidate-rc.mjs

```bash
node bin/candidate-rc.mjs 1.0.22   # prints 3 when v1.0.22-rc.2 is the highest that version's candidates have taken
```

`/release-check` names its candidate branch `candidate/v<version>-rc.<N>` before it pushes, and the build takes that
label as its name, so the two never disagree (JF-471). N is one past the highest rc of the version among the
`JClaw-candidate` builds' names, which it asks Jenkins for, and among the `candidate/*` branches on `origin`, which
`git ls-remote` lists from the working directory. Failed attempts count: a build is named once its Setup runs, and
`/release-check` keeps a branch whose build never started, so no number is used twice. It reads Jenkins' URL and
header as `candidate-vouch.mjs` does.

Exit 0 printed the number. Exit 2 means a malformed version, a config without the jenkins server, or a Jenkins or an
`origin` that could not be asked, and `/release-check` stops rather than guess a number.

## test-class-times.mjs

```bash
node bin/test-class-times.mjs compare <full sha>   # the class-time lines of /deploy's report
node bin/test-class-times.mjs slowest [count]      # prints the 9 slowest, comma-separated, such as ApiSkillsControllerTest,…
```

`/deploy` runs `compare` on the release commit once it is tagged (JF-968). It reads the backend classes' times from
the green `JClaw-candidate` build that tested the commit and from the green candidates of earlier versions among the
last 20 builds, skipping one whose test report Jenkins has deleted, and sets each class against two medians: of the
five newest, which show a class that jumped, and of the three oldest, which show a slowdown the recent median has
absorbed, as it does once three of its five builds carry it, and a creep across the suite that no one class shows. A
candidate of the same version is left out: it tested an rc of this release, not an earlier one. A class is flagged
at 1.5 times and 5 s or more over a median, a new class at 15 s, and the suite when the classes both sides ran grew
15% or more over the oldest median. On the shared Jenkins host, 1.5 times and 2 s flagged 4 to 7 classes a release
through noise alone, and 1.5 times and 5 s 0 to 2; the suite grew 3.7% to 10.5% over the oldest medians (2026-12-09).
Those are the numbers for 20 builds, all Jenkins kept then; it keeps 60 now, and medians from further back would flag
the suite's normal growth as a creep. Frontend suites, named by file, are left out. It reads Jenkins through
`jenkins-results.mjs`.

Classes that share a fixture each test JVM builds once are judged as one, by the sum of their times, under the same
thresholds (JF-1000). `ArchitectureTest.APP_CLASSES`, ArchUnit's import of `app/`, costs 3 to 5 s a JVM and lands on
whichever of its readers the JVM runs first, so each reader's own median misses it and the reader that carried it
looked 16 times slower in v1.1.8's candidate. The group is read from `test/` when `compare` runs: `ArchitectureTest`,
whose static initializer builds the field, and every class whose code, comments aside, names
`ArchitectureTest.APP_CLASSES`. A class that imports `app/` itself, as `WallClockDisciplineTest` does, pays every time
it runs and is compared alone. The report gives each group's sum against each median, and a flagged group names all
its classes in the `/test-profile` line. The sum, about 50 s, would hide one reader's own slowdown, such as
`RestartNarratorTest` doubling from 13 s, so each reader is also judged alone, needing 6 s more than a class: the import
raised one reader at most 5.27 s over its lowest time on the six green candidates Jenkins kept, #68 to #87. A reader's
rise of 5 to 11 s is flagged only once it moves the group's sum.

Exit 0 printed a report that flags nothing, and 1 one that flags something, ending with the `/test-profile` line to
run. Exit 2 means it could not compare: a malformed argument, a config without the jenkins server, a Jenkins that
could not be asked, no green candidate that tested the commit, or one whose report is gone. `/deploy` reports its
lines whatever it exits, and never stops on it.

`slowest` names the slowest backend classes of the latest green candidate, for `/test-profile` to profile.

## flaky-report.mjs

```bash
node bin/flaky-report.mjs        # the last 50 builds of JClaw-candidate
node bin/flaky-report.mjs 20     # the last 20
```

A test that fails now and then gets a ticket from this report, not a rerun (JF-966). It is a report, not a check: no
hook or build runs it, it files nothing, and it exits 0 whatever it lists. It takes each failed test, the backend's and
vitest's alike, of the last builds of the `JClaw-candidate` job, which are the ones that run the whole suite, and sorts
it into one of four lists:

- **Certain flakes**: another build of the same git tree passed the test. Two candidates of one tree can be two commits,
  since each check makes its own release commit. Few are expected, because most candidates test a tree of their own.
- **Suspected flakes**: the next build that ran the test passed it, and nothing in the commit range it prints reaches
  the test.
- **Not counted**: the next build passed it, but something that changed reaches the test and may be the fix.
- **Not judged**: no later build has run it, this clone lacks one of the commits, or it has no compiled classes for the
  test.

Each entry has the test, how many of the builds it failed in and which, the first line of its failure message and the
builds that passed it. A test that flaked in two or more builds also gets the summary of a Bug to file, cut to Jira's
255 characters. A test that failed, passed and failed again, with none of its failures certain and at most one
suspected, gets no summary, since a change may have fixed it each time. A list of its own, **perhaps flakes**, names
it: look for one cause behind its failures before calling it fixed. A build that passed a class counts as passing a
failure the class no longer reports, since a class that fails before its tests start reports one case in their place.

What reaches a backend test is what `select-tests.mjs` picks it for, at any number of hops and with the edges inside a
package that it leaves out: a file it names, a route it calls, a class it depends on, or a build or `conf/` file, which
reaches every test. A rule check, or a test that imports all of `app/`, is reached by any Java source. A file in a
folder reaches a rule check that names the folder in quotes, and any other test that opens it with `Path.of("…")`. For
a vitest file it is any file under `frontend/` but another spec, any page of the user guide, or a file it names, since
Nuxt's auto-imports leave no imports to follow. Five limits follow:

- Most ranges reach most of the suite, so a flake is more often listed as not counted than as suspected. Of the 19
  ranges between the 20 candidates Jenkins held on 2026-12-25, 14 reached 910 or more of the 1,090 backend classes, a
  two-file one among them, and 12 reached every vitest file. A Bug summary therefore comes late or never for some
  recurring flakes, which is what the perhaps list is for.
- A test that reads a folder some other way, such as through a helper class, is not reached by the files in it, and a
  fix to one of them leaves the test suspected.
- The class graph is this checkout's, standing in for the older commits', and needs
  `./gradlew compileJava compileTestJava` first. Without it, only certain flakes and vitest's are judged.
- A range is compared end to end, so a change undone within it does not count.
- A suspected flake can still be a test that depends on what another class in its JVM left behind, as
  `ApiConversationsWaitingTest` did in #112. That is a defect to file, not a reason to rerun.

It reads Jenkins through `jenkins-results.mjs`. The Jenkinsfile keeps 60 builds so that the default 50 are there to
read, and a test holds the two numbers together. Exit 2 means there is no report: a malformed argument, a config
without the jenkins server, a Jenkins that could not be asked, or no finished build.

## jenkins-results.mjs

The one reader of a Jenkins job's test results, and of the builds they belong to, for the scripts that judge those
results, so that all of them tie a build to the same commit (JF-966). It takes the job by name:

- `jenkinsAt(configPath)`: Jenkins' URL and header, found as `candidate-vouch.mjs` finds them, or null.
- `listBuilds(jenkins, job, count)`: the newest builds, newest first, each with the `commit` it ran on and
  `failedTests`, null for a build with no test results. The commit is the one a green build recorded, or, for a failed
  build, which records none, the revision it checked out.
- `testReport(jenkins, job, number, { cases })`: a build's suites with their seconds, and with `cases` every test's
  status and failure message, about 3.5 MB a build. Null when Jenkins holds none.

`test-class-times.mjs` and `flaky-report.mjs` import it.

## test-profile.mjs

```bash
node bin/test-profile.mjs --classes ApiChatControllerTest,SecretRedactorTest [--out <dir>]
node bin/test-profile.mjs --top 9   # the slowest in this checkout's recorded queue times
```

It profiles `HEAD` in a temporary detached worktree, `.claude/worktrees/tmp-test-profile-<stamp>`, running
`./gradlew test --rerun -PtestJvms=1` with async-profiler sampling CPU every 5 ms through a Gradle init script, and
removes the worktree when done. Three FunctionalTests of 0.5 to 3 s, or the smallest FunctionalTest sources when
none has a recorded time, run first, so the JIT and the class loader are warm before the first class it reports.
Each class's window is the test queue's record of it, from its claim file's time to its done file's
(`.gradle/play/test-queue/run/`), and `jfrconv` cuts the recording to that window. The report, `report.md` in the
output directory with the recording and each class's collapsed stacks, gives each class's wall time, CPU and busy
cores, then its CPU by area (JIT compiler, garbage collector, class loading, H2, Hibernate, regex, logging, JSON, file
system), the hottest frames and the nearest code outside the JDK calling each. Under half a core busy, it says the
time is waits or child processes, which a CPU profile of the JVM cannot show.

It refuses while a test JVM, a Gradle test run or a pre-push hook runs anywhere on the Mac, naming their process ids
and never their command lines, so a profile never measures another run's load. It needs async-profiler's library
(`/opt/homebrew/lib/libasyncProfiler.dylib`, or `ASYNC_PROFILER_LIB`) and `jfrconv` (on `PATH`, or `JFRCONV`).

Exit 0 means every class passed and was profiled. Exit 1 means a class failed or did not run, or Gradle failed, and
`run.log` in the output directory says why. Exit 2 means nothing was profiled: a malformed argument, an unknown class,
no recorded times for `--top`, a missing profiler, another test run, a worktree or Gradle that could not start, or a
run that wrote no recording.

## session-tokens.mjs

```bash
node bin/session-tokens.mjs              # this checkout's three most recent sessions
node bin/session-tokens.mjs --last 5
node bin/session-tokens.mjs <transcript.jsonl> ...
```

It reads Claude Code's session transcripts, `~/.claude/projects/<the main checkout's path, each non-alphanumeric a
dash>/*.jsonl`, and reports for each session: the API calls; the tokens read from and written to the prompt cache,
the input and the output, from each reply's usage, counted once per message; the context re-read per call; and the
records that grew that context: instruction files loaded on entering a folder (`nested_memory`), hook text by hook,
the skill listings, tool-result sizes by tool, images in tool results, and repeated reads of a file and range
already read. Record sizes are estimated at four characters a token. Deferred-tool records are listed apart, as
the harness's bookkeeping, an upper bound rather than context. Nearly all of a long session's tokens are its
context re-read on every call, so the records that stay in that context are what the report ranks (JF-1372).

It prints counts and sizes only, never a transcript's text, a file it read or a hook's message. Exit codes: 0 with
the report, 1 when no transcript folder exists, 2 on an option it does not know.

## land.mjs

```bash
node bin/land.mjs criteria <KEY> > evidence.json        # the ticket's acceptance criteria in Jira, as evidence to fill in
node bin/land.mjs evidence <branch> evidence.json       # records it for the landing
node bin/land.mjs red <branch> [--tests <name>,...]     # a bug's tests over the code from before the fix
node bin/land.mjs reviewed <branch> --by "<who>"        # after a passing review: ties it to the branch's content
node bin/land.mjs delta <branch>                        # the diff of what changed since that review
node bin/land.mjs approve <KEY>                         # the operator, in their own terminal: the items the ticket names, before the work
node bin/land.mjs approve <branch>                      # the operator, in their own terminal: the change itself, at landing
node bin/land.mjs land <branch> [--tests <name>,...]    # checks and tests the branch, then fast-forwards main
node bin/land.mjs land <branch> --unreviewed "<why>"    # the same, for a ticket no review covers
node bin/land.mjs land <branch> --no-red "<why>"        # the same, for a bug no test can show
node bin/land.mjs show <KEY>                            # the ticket's latest landing, as text for the Jira comment
node bin/land.mjs audit [<from>]                        # what landed since the last v* tag past it, or with a gap
```

The one way a ticket's branch reaches `main` (AGENTS.md Policy, JF-1492). `land` runs the tests itself, on the commit
that lands, so "tested" is never the word of the agent that wrote the code. In this order, it:

- refuses a branch whose worktree has uncommitted changes or that holds another ticket's commits beneath its own
  (JF-1531);
- refuses a branch that is not rebased onto `main`, a commit not signed by the main checkout's own `user.email`, and an
  uncommitted edit in the main checkout to a file the branch changes;
- compares the branch with its recorded review. It replays the reviewed commit over the branch's present base with `git
  merge-tree` and compares the trees, so a clean rebase keeps the review, while any other change to its content voids
  it, a resolved conflict and a whitespace-only edit included, and so does a conflict over a file `main` deleted, which
  leaves no markers in the tree;
- refuses a ticket with no recorded evidence, or whose evidence leaves out a criterion the ticket lists in Jira, and a
  `bug` branch with no failing run or whose test files differ since it in the same replay. When Jira cannot be read, it
  goes on and the record says the criteria were not compared;
- refuses a change to the rules agents work under that its reviewer has not passed, and a loosening on the operator's
  list that they have not approved (below), listing each with the reason it counts;
- waits up to 30 minutes for another ticket's landing to end, and then as long for a full suite or `/deploy`'s pre-push
  hook. It refuses as soon as `main` or the branch moves meanwhile, having run nothing (JF-1539);
- runs `./jclaw.sh check`, then every `test/*Test.java`, `frontend/test/` and `*.test.mjs` test file the branch
  changes and every one `--tests` or the evidence names (a Java class by its name), then `./jclaw.sh check-arch`. It
  reads each test's own JUnit report, so a class that did not run is refused rather than taken as green. A class whose
  every test was skipped lands, named as proving nothing, but is no evidence for a criterion. The Playwright specs need
  a live instance and are not run;
- refuses if `main` or the branch moved meanwhile, fast-forwards `main`, and writes the landing's record.

**A branch stacked on another ticket's** (JF-1531) is compared from that ticket's last commit, so its review, approval
and failing run cover its own commits alone and outlive the other ticket's landing. Compared from `main`, an unchanged
patch read as changed once the lower ticket had landed, wherever both had changed the same lines (JF-1493, 2026-12-26).
A commit belongs to the ticket its subject names, and the branch is stacked on another's when that one's commits lie
beneath all of its own and the ticket has a branch or a landing record. Another ticket's commits above or merged in
among its own count as the branch's: its review covers them, and they land with it. Once the lower ticket has landed,
`land` prints the `git rebase --onto main` that leaves its commits out, and lists each commit that rebase drops. If one
is the branch's own work, such as a revert, name the branch's ticket in its subject and run `land` again: renaming gives
the commits new hashes, so the command printed before would still drop it.

**A review recorded again** over code the last one did not cover, such as a later fix, a resolved conflict or a lower
ticket's commits taken over, keeps that last one: who, which commit and when. The landing's record, `show` and `audit`
name them all, so `git range-diff` can show what changed while git still holds the earlier commit. Recorded again over
the same code, it replaces the last one without a trace.

**One landing at a time** (JF-1539): a landing holds `turn.json` beside the records, which names its ticket, process and
start time, and gives it up however it ends. The next one takes over a turn whose process is gone, or that it cannot
read, so a killed landing holds nothing up. The turn saves a run that another landing would waste. What keeps an
untested commit off `main` is the check, after the tests, that `main` has not moved, since a commit can reach it without
this script.

A deleted test file is not run, nor is an abstract base class. Name the tests that cover the changed code with
`--tests`: it cannot tell which those are.

**Evidence** (JF-1493) has one entry per criterion: `{"criterion": "…", "tests": ["FooTest#method",
"bin/x.test.mjs"], "unverified": "…"}`. It names tests, says why the criterion is unverified, or both. `#` narrows a
test to one case, by the name its report gives it: a parameterized test reports each case under its display name, never
the method's, so name its class. `criteria` reads the list items and table rows, or the prose where there are none, under
each heading that says Acceptance or Done when and under its subheadings; a paragraph beside a list is left out. For a
ticket with none it prints the summary, and the landing's record says the ticket lists none. The landing proves that a named test ran and passed on the
commit that lands. Whether it covers the criterion is the reviewer's to judge.

**The failing run** puts the branch's files under `test/` and `frontend/test/` and its `*.test.mjs` files over the
commit the branch started from, in a temporary worktree, and runs the tests the branch changes and those `--tests`
names. It records for each whether it failed, passed, was skipped, did not compile or did not load, with the first
messages, and is refused when none failed. Read those messages: a test may fail there for want of a file git ignores,
which says nothing about the bug. A test that did not compile shows only that it needs something the fix adds, so prefer
one that runs and fails. The landing runs every test that failed there again, and each has to pass with the fix.

**A change to the rules agents work under** lands only once a reviewer passes it (JF-1541). `control-plane.mjs` finds one
(JF-1494):

- any change to a file that enforces a rule, which `ENFORCING` in `policy-guard.mjs` lists: the guard, the hooks and
  what registers them, `land.mjs`, the factory's merge check, the `Jenkinsfile`, the license check
  `gradle/third-party-notices.gradle.kts`, and the release path's scripts and commands;
- in a rule kept as data, only what loosens it: an exception added to a list in `archunit_store/`, where neither a
  listed method's new parameters or line number nor a list that arrives with a new rule's test counts; a rule dropped
  from its `stored.rules`; an action added to `INTENTIONALLY_UNGATED` in `ArchitectureTest`; any setting in
  `conf/archunit.properties` but a `freeze.` switch at false; an entry added or changed in
  `gradle/third-party-licenses.json`, in the fields the notices script judges it by, which also counts as a whole when
  it is gone, moved or no longer JSON, and a line of `gradle/third-party-notices.gradle.kts` that opens it, dropped or
  changed; automerge turned on, outright, by a preset or by one of the legacy values `"any"`, `"minor"` and `"patch"`
  that Renovate's configuration migration turns on, in any file Renovate takes its configuration from (`renovate.json`,
  `.jsonc` or `.json5` at the top level or in `.github/` or `.gitlab/`, `.renovaterc` with those endings or none, and
  the `renovate` section of the top-level `package.json`), one of which also counts when it is gone or no longer JSON5,
  since another could then take its place; a rule removed from `ArchitectureTest`, `CapabilityRulesTest` or a
  conformance test, or switched off by `@Disabled`, any of JUnit's `@Disabled…` and `@Enabled…` conditions or
  `@ArchIgnore`, each annotation known by its last name (`@org.junit.jupiter.api.Disabled` too) and each rule by its
  name, so a rule renamed counts as one dropped; and any change to AGENTS.md's Policy section. The Java is read as javac
  reads it: its Unicode escapes are translated first, so `// x \u000a` ends its comment there, a backslash after an odd
  number of others starting none, and a line comment ends at a CR as at an LF. Its comments and text blocks are then
  left out, so neither stands for a rule, an annotation or the one `INTENTIONALLY_UNGATED` declaration; another such
  declaration makes the list unreadable, which counts. Its names are read between its `Set.of`'s own parentheses,
  matched where no string or comment can hold one, so a name such as `");"` ends nothing, and each is read as Java reads
  a string literal; anything but string literals, commas and comments between them, a text block among them included, or
  no `;` straight after, makes the list unreadable too. A JSON5 line comment ends at any of its line terminators (LF,
  CR, U+2028, U+2029), and a line-based file such as `conf/archunit.properties` or a store is split at a CR as at an LF,
  as Java's Properties and ArchUnit read them. A loosening of the access gate, the license lists, Renovate or a rule
  test comes with its exact item: the action, the entry with the fields it is judged by, the automerge with the whole
  object that holds it and its value, or the rule's name. A license entry's prose changed alone, its note, reason,
  source, evidence, or a jar's license or notice file, counts too, though not as an item, so its reviewer reads it.

**Main's line check, kept as a second pass.** The readers above read each format as its own tool does, and a gap in one
would let a loosening through. So `control-plane.mjs` also runs the line-based check of 714a6de95 over the same files:
the exemption list's regular expression, `@Disabled` and `@ArchIgnore` on a line, the count of lines that begin with
`@Test`, a line that turns automerge on in a Renovate file (not `package.json`, which main never read), the license
lists by their whole entries, and the line rules of the stores and `conf/archunit.properties`. Each of its findings is
matched to one of the readers' at most, for the same thing: an exemption by the same exemption, or by the list found
unreadable, never by a rule of that name, a license entry by its name, a disabled rule by its line, an automerge by the
line its place is written on, dropped rules by their number, and any other by its reason. One no reader's finding
accounts for is reported as well, as "by the line check alone": on the operator's list with no item where its rule is,
so only an approval at landing covers it, and as a finding for the reviewer elsewhere. The two never find less than main
did, which the review's fuzzed cases pin. The price is that what only looks like a loosening to a line, such as an
`@Disabled` in a comment or a string, a line re-indented, a comment beside an automerge or in the exemption list, or
`@Disabled@Test`, which the count reads as a rule dropped, waits for the operator at landing.

It does not find the changes below. Each marked *probed* was put through `loosened` in that form and gave no finding.
That the form really switches a rule or an automerge off rests on JUnit's or Renovate's documentation, as each says,
not on a run of either:

- a rule weakened in its test's body, such as an `Assumptions` call that skips it;
- a rule method made private, static or non-void (*probed*). JUnit's documentation of `@Test` says such a method is no
  test method. Whether this project's JUnit then warns or fails the run was not tried;
- a test class or a tag left out of the run in `build.gradle.kts`, by its JUnit filters or an `exclude`, or a rule
  switched off by an extension JUnit detects by itself (*probed*: a change to `build.gradle.kts`, and a new
  `META-INF/services/org.junit.jupiter.api.extension.Extension` entry). JUnit documents that an `ExecutionCondition`
  can switch a test off, and that it loads extensions through `ServiceLoader` while
  `junit.jupiter.extensions.autodetection.enabled` is on, as `build.gradle.kts` sets it, for the classes its `include`
  names;
- an annotation of the project's own that carries a JUnit condition;
- an exemption written in `CapabilityRulesTest`;
- automerge turned on in a Renovate preset kept in another file or repository and named in `extends`, as
  `github>owner/repo` or `local>owner/repo` are (*probed*). Renovate's preset documentation says each loads from where
  it is named. Only a preset whose own name holds `:automerge…` is found;
- a package rule that sets `automerge: false` removed, which leaves an earlier `automerge: true` in force (*probed*).
  Renovate documents that a later package rule overrides an earlier one;
- a package rule without automerge that changes, for the packages an automerge rule matches, one of the settings that
  decide it, such as a later rule's `minimumReleaseAge`;
- a check dropped from `jclaw.sh`, whose `check` and `check-arch` `land` runs from the branch.

None of these starts a reviewer by itself; one that another change in the branch starts may notice them.

`land` then runs, in a temporary worktree at the commit that lands, the `*.test.mjs` files `main` has that name a
changed rule file. The branch's own may have been weakened with it. Where the branch changed one, its own copy runs
after it, which shows the tests it dropped or skips. One that fails, or that the branch deletes, refuses nothing by
itself, since a wanted change breaks some, but the reviewer is told. The reviewer is also told which rule files no such
test names, as with most of the factory's. The reviewer reads a worktree of its own, as these tests run the branch's
code in theirs.

The reviewer (`rule-review.mjs`) is a `claude` process `land` starts itself, so that it took place is not the word of
the agent that wrote the change. It gets the ticket's summary and description, the diff and those failures, with the
instructions in `main`'s copy of the script. It can read that worktree and nothing else, and loads no instruction file,
setting, hook or MCP server. It names each rule loosened with the sentence of the ticket that asks for it, and the
change lands only when it passes and each has one. `land` looks that sentence up in the ticket: a quote it does not
find, a timeout after 20 minutes, or any other missing verdict refuses the landing, and the next try asks again. Agents
write tickets too, so it also compares the sentence with the ticket as Jira's history has it from when work began, at
the move to In Progress, the first commit or an earlier review, whichever came first. Words added since still count, but
the reviewer is told, and so are the operator, `show` and `audit`.

A verdict, like a review, survives a clean rebase and no other change to the branch; a change to the ticket's text ends
it too. Every verdict is kept, also past a landing, so a refusal stands for the code and ticket it was about: landing
them again does not try another reviewer, whatever the branch held in between. A landing that changes a rule ends every
pass of its ticket, so a change that was undone needs another. Each later reviewer is told of every refusal, and `show`
and `audit` list them. Two landings of one ticket take turns at the review. The operator is told of each such landing,
with the command that undoes it (below). They can overrule a refusal with `approve <branch>`, which shows the diff and
the refusal and wants the ticket's key typed; it needs a terminal, and the guard refuses an agent's call of it.

**The operator's list** (JF-1555). Agents write tickets too, so the reviewer's check that a ticket asks for a loosening
does not stop an agent that wrote the ask itself. A loosening on the operator's list also needs the operator's own
approval, which `land` checks with no reviewer's judgment:

- before the work, as exact items: automerge turned on in a Renovate configuration file (where it sits: `top level`, or
  the whole object that holds it, such as a package rule or `lockFileMaintenance`, as canonical JSON, then the key or
  preset, below), an action exempted from the access gate in `test/ArchitectureTest.java` (the action), a rule dropped
  from or switched off in `CapabilityRulesTest` (its name), an entry added to `gradle/third-party-licenses.json`, or a
  change to a field of one that the notices script judges (its section and name, then those fields, below), a change to
  its prose alone going to the reviewer, and a line of the notices script that opens that file (the line). Each acts as
  soon as it lands or crosses a trust or license line, and each is one item `control-plane.mjs` reports, which can be
  named before the code exists and matched with no judgment. An approval for automerge in one package rule does not
  cover it at the top level, in a rule that matches more, or in the same rule edited, and one for a license entry does
  not cover another license id;
- at landing, once the operator has seen the change: a loosening the reviewer names in an enforcing file or in
  AGENTS.md. That code or text does not exist before the work, and it acts as soon as it lands. A reviewer's loosening
  `land` cannot place in a file of the branch waits too, when the branch changes either.

Every other loosening lands on its reviewer's pass alone, as under JF-1541: a frozen exception in any `archunit_store/`
list, `CapabilityRulesTest`'s included, a change to `stored.rules` or `conf/archunit.properties`, and a rule of another
rule test dropped or disabled. So does a change to an enforcing file or to AGENTS.md's Policy section in which the
reviewer names no loosening.

A ticket names its items in its description, under a heading `Loosenings to approve`, a line each in a `{noformat}`
block, as `<file>: <item>`, the item exactly as `land` reports it:

```
h2. Loosenings to approve

{noformat}
renovate.json5: packageRules {"automerge":true,"matchPackageNames":["vitest"],"matchUpdateTypes":["patch"]}: automerge: true
renovate.json5: top level: extends: :automergeMinor
test/ArchitectureTest.java: controllers.ApiController.status
test/CapabilityRulesTest.java: noJdkHttpClientInApp
gradle/third-party-licenses.json: modules: com.example:library = {"license":"MIT"}
{noformat}
```

An automerge's item holds the whole object that turns it on, a package rule with all of its fields, keys sorted at every
depth, so that dropping its `minimumReleaseAge` or adding `ignoreTests` is another item. The top level's own settings
that decide whether, how or when an automerge happens go before each item, as every package rule takes them in:
`automergeType`, `automergeStrategy`, `automergeSchedule`, `automergeComment`, `platformAutomerge`, `ignoreTests` and
the older `requiredStatusChecks`, `minimumReleaseAge` and the older `stabilityDays`, `internalChecksFilter`,
`internalChecksAsSuccess`, `prCreation`, `prNotPendingHours` and `dependencyDashboardApproval`, by Renovate's
configuration options.

A license entry's item holds only the fields the notices script judges it by, so a ticket can name it before the
work: `name`, `license` and `notBundled` in `jars`, whose name is the one a `permissiveLicenses` record goes by, and
`notBundled` keeps the record from counting as stale; `license` in `modules`, `js` and `skills`; `name`, `license` and
`licenseFile` in `files`, whose license file the script then excuses from its check for a license file no record
covers; `names` and `usedBy` in `copyleftOutsideBundle`; `open` in `permissiveLicenses`, which lets a LicenseRef-
license count as open; and none in `jsAlsoShipped` or `ownSkillAuthors`, whose item is the name alone. A section the
script comes to read later is judged by the whole of each entry, until it is listed. `comment` is read by nothing.

A refusal prints each item it wants exactly so, ready to copy into the ticket.

The block keeps Jira from reading an item's `*`, `_` or braces as markup. `approve` takes a ticket's key, such as
`JF-123`, or a branch, which always holds a slash. `node bin/land.mjs approve <KEY>` reads the ticket from Jira, refuses
a line that names no file and item or a file not on the list, shows the lines and wants the key typed. It records them,
with the time, in `items/<KEY>.json` among the landing records, so a later edit of the description changes nothing that
was approved; run again, it replaces them. `land` matches each such loosening that `control-plane.mjs` finds to one
approved item, exactly, before any reviewer starts, so the reviewer's verdict neither adds to the match nor takes from
it. One that matches none stops the landing, which names it and both commands, and so does one that no item can name,
such as an exemption list that can no longer be read. A landing uses up the items it makes, so making one again needs
another approval.

A loosening that waits for the operator at landing stops `land` once its reviewer passes the change. `approve <branch>`
shows the diff of each rule file the branch changes, then what waits for the approval (the loosenings the reviewer
named in enforcing files or AGENTS.md, and any item not approved before the work), then any refusal. An
approval at landing covers everything on the list, data rules included, and stands in for the review: the same code
lands without a second one, also after a clean rebase, and code changed after it needs both again. The landing's record
keeps each loosening on the list with how and when the operator approved it, which the landing's output and `show`
print.

**The notice** of each landing that changes a rule goes out twice: as a macOS notification, and through ntfy, which
reaches the operator away from this Mac. ntfy's settings are kept outside the repository, as they hold the token, in
`~/.jclaw-land/ntfy.env` (`JCLAW_NTFY_ENV` names another file), one `KEY=VALUE` a line:

```
NTFY_URL=https://ntfy.example.com
NTFY_TOPIC=landings
NTFY_TOKEN=<the publisher's write-only token>
```

`NTFY_URL` is the server's root address, where the notice is posted as JSON with the topic; the token is sent when
there is one. A notice that could not go out either way, a missing settings file included, is reported in the landing's
output and undoes nothing, and no report quotes the file.

`land` and `approve` run only as the main checkout's copy, since a branch's own copy would judge the branch by the rules
it changes. Both refuse while the main checkout's copy of `land.mjs` or of a script it loads (`LANDING_SCRIPTS`) differs
from `main`, since that copy is what runs (JF-1498); with `subagent.acp.sandbox` on, a coding run that edits JClaw
cannot write those files at all. `audit` lists every such change on `main`, landed by this script or not, with who
passed it, and the factory still refuses to merge one. Over the month to 2026-12-25, 28 of 527 tickets made such a
change.

The records are JSON files in `landing/` under the repository's shared git directory, which every worktree reaches and
nothing pushes. `audit` reads them for `/release-check`: it lists each commit on `main` that names a ticket and has no
record, and each ticket that landed unreviewed, with a review recorded again over code the one before did not cover,
with a criterion unverified or with no failing run. For each loosening on the operator's list it says how and when they
approved it, and it lists one that landed without their approval, by a commit outside this script or by a landing
recorded before JF-1555. A landing uses up its records but the verdicts, so a ticket's next
branch needs its own. `audit` wants no record of the factory's merges, which `.sandcastle/merge.ts` checks itself, nor
of what landed before this script did.

All this catches mistakes, not a deliberate bypass: agents run as the operator, so one could write a record itself, an
approval among them, or put a sentence into the ticket, and who made the ordinary review is only what `--by` says. Exit
codes: 0 when done or nothing is listed, 1 when it refused or listed something, 2 when misused or a tool could not run.

## jira-release.mjs

```bash
node bin/jira-release.mjs tickets v1.0.20 <REL>                    # JF-453 JF-462: the keys the range's subjects name
node bin/jira-release.mjs record v1.0.21 2026-11-17 "<description>" JF-453 JF-462
node bin/jira-release.mjs done v1.0.21 JF-453 JF-462               # each in Review with that Fix Version goes to Done
node bin/jira-release.mjs close JF-411 "Research complete."         # work done with no commit: the reason, then Done
node bin/jira-release.mjs drop JF-412 "Folded into JF-410."         # nothing delivered: close, then out of every count
node bin/jira-release.mjs audit                                    # the tickets out of step since the last v* tag
node bin/jira-release.mjs estimate JF-238=1 JF-245=5               # story points, on 1, 2, 3, 5, 8 or 13
```

`/deploy` runs it once a release is tagged (JF-462), so Jira says which release shipped each ticket and nothing that
shipped waits in Review. `tickets` prints the `JF-<n>` keys the commit subjects of a range name, each once, in number
order. It reads subjects alone, since a ticket's commits put its key in the subject, while a body can name any
ticket. `record` creates the version, released and dated, when Jira has none by that name. It then adds it to each
ticket's Fix Versions, with an add rather than a set, so a ticket keeps the release it first shipped in. `done` moves
each ticket in Review that carries the version to Done, by whichever transition Jira offers to Done. It leaves any
other ticket as it is, a key passed by mistake included.

`close`, `drop` and `audit` keep Done meaning released (JF-504), since the policy guard refuses a Jira MCP move of a JF
ticket to Done. `close` and `drop` are the other ways there, for a ticket that ships no code, and both refuse when a
commit subject on a local or remote-tracking branch names the key, since that ticket reaches Done at its release.
`close` is for work done with no commit to name it, such as a spike whose research is finished, a verification task
or an epic whose stories have shipped: it posts the reason as a comment, then moves the ticket to Done, and leaves one
already Done. It also marks an epic's Epic Status done, since Jira keeps that field apart from the workflow status and
the backlog's Epics panel lists every epic it leaves open. On an epic already Done it adds only that mark, which
repairs one closed before `close` set it. Its sprint, points and Fix Version stay, since that work counts as delivered. `drop` is for a ticket that delivered nothing, such as a
won't-do, a duplicate or a superseded story (JF-555). It posts the reason after a line saying no code was delivered,
moves the ticket to Done, and then takes away what would count it as delivered. It takes the ticket out of an open
sprint, because Jira counts a Done ticket's points as completed when its sprint closes and `/backlog-grooming` sizes
later sprints from those counts. It clears the Story Points and the Fix Versions, and marks an epic's Epic Status
done, which takes the epic out of the backlog's Epics panel. On a ticket already Done it clears whatever is left, which
repairs one closed earlier with `close`, and with nothing left it changes nothing. `audit` changes nothing. From the last `v*` tag before `HEAD`, or the ref given, it lists each key the
range's subjects name that is not in Review (To Do, In Progress, Done with no released Fix Version, or missing from
Jira), and each JF ticket in Review the range does not name, whether a release already carries it or not. A Done
ticket a release carries may be named again by a follow-up commit. `/release-check` runs it and reports what it lists.

`estimate` gives each `<key>=<points>` ticket its story points, on the scale the project's estimates use (1, 2, 3, 5,
8, 13), through the board's estimation endpoint: Story Points is on no edit screen, so the Jira connection's update
cannot set it (JF-1415). It leaves an estimate already there, since re-estimating is the operator's call, and an epic,
whose stories carry its points. A Bug or Task takes points only once the field's context includes its type; until then
Jira's 400 is reported with its own words.

It calls Jira's REST API with the `JIRA_URL` and `JIRA_PERSONAL_TOKEN` of the `jira-confluence` MCP server in
`~/.claude.json` (`JCLAW_CLAUDE_JSON` names another file), so it holds no secret of its own, and it never prints the
token. That server's own create-version call fails on this Jira. Exit 0 did everything asked, or found everything in
step. Exit 1 is `close` or `drop` refusing, with Jira not asked, `audit` listing a ticket, or `estimate` leaving one
as it was. Exit 2 means a malformed argument,
a range or branches git cannot read, no `v*` tag for `audit` to start from, a config without the server, or a refusal
from Jira, which stops the run after the lines for what it did.

## policy-guard.mjs

```bash
node bin/policy-guard.mjs hook               # a PreToolUse event on stdin
node bin/policy-guard.mjs pre-push REMOTE    # git's pre-push ref lines on stdin
```

Two layers share one set of rules. `hook` is the command layer: `.claude/settings.json` and `.codex/hooks.json` run it
before each tool call, and it prints a deny decision or nothing. Codex runs a project hook only after the operator
trusts it once with `/hooks`, and again after it changes. `pre-push` is the ref layer: it sees what the command layer
cannot, the refs a push really carries, including names fed through `xargs` and a push from a script. It exits 1 to
refuse, and runs ahead of `JCLAW_SKIP_TESTS`, which skips the tests and never the guard.

The command layer refuses:

- **`git push`**, except the forms below;
- **skipping hooks**: `--no-verify` or any abbreviation of it down to `--no-v`, `git commit -n`, any change to `core.hooksPath`, and `JCLAW_SKIP_TESTS`;
- **`git stash` with untracked files**: `-u`, `-a`, `--include-untracked` down to `--inc` and `--all` down to `--a`;
- **a whole-tree add or commit in the shared main checkout**: `git add` with `-A`, `-u` or `--no-ignore-removal` and
  no path, or a path of `.`, `:/` or `*`; `git commit -a` or `--all`, or a whole-tree path. A worktree of one's own
  is left alone;
- **landing a ticket's branch in the shared main checkout** other than through `land.mjs` (JF-1492): `git merge`,
  `rebase`, `reset`, `cherry-pick` or `pull` given a commit that a ticket's branch holds and `main` does not, whether by
  branch, SHA or range. A shell variable, a substitution or `xargs` in its place is refused as well, since its value is
  not known yet, unless it sits under `origin/` or `github/` or is a path after `reset --`. In a directory only a
  variable names, a `merge` of a ticket's branch is refused. The factory's `agent/<KEY>` branches and the commands' own
  merges pass, and so does moving `main` by other means, such as `checkout -B` or `update-ref`: this stops a mistake,
  not a bypass;
- **an edit of a file that enforces a rule, in the shared main checkout** (JF-1494): the edit tools, a redirect, `tee`,
  `sed -i` and `perl -i` on a file `ENFORCING` lists. In a worktree it passes, since `land.mjs` has it
  reviewed before it lands. Another way to write it, such as a script, is not caught;
- **`land.mjs approve`**, with which the operator approves a ticket's items or a branch's change to the rules, or
  overrules a refusal, in a terminal of their own (JF-1494, JF-1541, JF-1555). The guard unwraps the commands that
  would hand it a terminal, as it unwraps `env` and `nohup`: `script` (the command after its file, or its `-c`),
  `unbuffer`, and `expect` where its `-c` text or a heredoc spawns `node` by that plain word. What it cannot see is
  outside what it stops: `tmux`, `screen`, `ssh -t`, `osascript`, `python -c` with `pty`, a script piped to `expect` or
  kept in a file, and a Tcl word in the spawn line, such as `{node}` or a variable set before it;
- **a Jira MCP move of a JF ticket to Done**: the transition tool moves one only to To Do (11), In Progress (21) or
  Review (41), and refuses any other id, so a renumbered workflow fails closed. Done goes through `jira-release.mjs`
  (JF-504);
- **stopping the instance**: the `jclaw.sh` subcommands the Policy block names, run directly or through the `jclaw`
  shim (`jclaw.cmd` on Windows), which reaches the test install too; `kill` aimed at the pid in `server.pid` or at
  ports 9000 or 9443; and `pkill` or `killall` that names `server.pid` or those ports, whose pattern matches `java` or,
  under `pkill -f`, the server's command line, or that gives no pattern but a user, group, parent or tty to match.
  `pkill -v` is judged inverted. Patterns are judged as JavaScript regexes, so one that does not compile, uses a POSIX
  class such as `[[:alpha:]]`, or still holds a shell expansion or substitution is refused. A `pkill -f` refused only
  through the server's command line gets its own message, which points at `pgrep -fl` first: that command line names
  every library JClaw loads, so a cleanup such as `pkill -f playwright` reaches it by accident. A signal-0 probe passes,
  and all of these pass when the command carries `JCLAW_OPERATOR_APPROVED=1`. The agent asks in chat and adds the
  prefix on the operator's yes; nothing stops it adding the prefix unasked, so this catches forgetting.
- **work in the play1 fork** (`/opt/play1`; JF-1358, JF-1382), whose reads alone fail closed, on the operator's
  word: an Edit, Write, MultiEdit or NotebookEdit whose path lands there, symlinks and `..` resolved; git pointed
  there by `-C`, a `cd`, `--git-dir`, `--work-tree` or `GIT_DIR`, unless its subcommand reads (`log`, `show`,
  `diff`, `status`, `rev-parse`, `ls-files`, `for-each-ref` and the like, and `worktree list`) with no `-c` and no
  `--output`; and any other shell command that names a path there, runs there (after `cd`, `pushd` or `env -C`) or
  redirects into it, unless it reads: `cat`, `head`, `tail`, `grep`, `rg` without `--pre`, `ls`, `wc`, `diff`,
  `stat`, `find` without `-exec` or `-delete`, `unzip -l` or `-p`, `jar tf` and `javap`. A parent of the fork
  (`/opt`) or a glob that may match it (`/opt/pla*`) reaches it too. In a line that reaches the fork, a command whose
  words are not known until it runs (an expansion, `xargs`' arguments, a `cd` it cannot resolve) is taken to reach it
  as well, and the fork's path written in a command's text or heredoc counts as naming it, except in git's messages;
  so a JClaw file whose text names the fork is changed with the Edit tool. `env -S`'s string is read as the command
  it runs; a brace counts as a glob, and `/*` reaches the fork; a shell or interpreter, by any version of its name
  (`python3.12`), given no program as an argument or its input as a file (`/dev/stdin`, `/dev/fd/0`) reads its
  program from that input and counts as unknown; and a bare `pushd`, `pushd +N` and a bare name a `CDPATH` resolves
  are directories it cannot name. git in the fork also refuses an attached `-c`, `--config-env`, and environment that
  makes a read run a program or write a file (`GIT_CONFIG_*`, `GIT_EXTERNAL_DIFF`, `GIT_PAGER`, `PAGER`,
  `GIT_SSH*`, `GIT_EXEC_PATH`, `GIT_ASKPASS`, `GIT_TRACE*`) named anywhere in the line.

Both layers pass only a commit on `main` whose subject is exactly `Release vX.Y.Z`, pushed from the main checkout on
`main` to `origin` or `github` as `HEAD` or by its full SHA, that commit's own `vX.Y.Z` tag pushed alone (JF-503), the deletion of `renovate/*`
and `candidate/*` branches on `origin`, and `/release-check`'s candidate: its `Release vX.Y.Z` commit, whose one
parent is on `main` and which changes `conf/application.conf` and at most the regenerated `THIRD-PARTY-NOTICES.md` (JF-502), pushed from the main checkout on `main` by its full
SHA to `origin`'s `candidate/v<version>-rc.<N>`, where the version is the one that commit's `conf/application.conf`
carries, which the ref layer lets be created but never moved, so its build tests the commit it was made for (JF-448,
JF-471). A deletion also takes a branch named for its commit, the form before JF-471. `pre-push` runs no tests for a push of candidates alone, since their Jenkins build runs the whole suite. The ref layer also requires a fast-forward of the remote's `main`, so a forced push cannot roll it
back. `/deploy` pushes by SHA, so a commit another session lands between its two pushes goes out in neither. `pre-push`
tests the checkout, so a named commit that is not HEAD passes only if it was already tested.

It reads flags, not text: a commit message or heredoc that mentions a refused flag passes. It judges HEAD when the call
starts, so `git commit … && git push` in one call is refused, and it fails closed on a `cd` it cannot resolve. It stops drift and accidents,
not an agent that writes a refused command into a script and runs it, though the ref layer still sees that script's push
unless it skips hooks. Not checked: a `sed` into a skill, Codex's `apply_patch` edits, `kill $(pgrep …)`, `kill` of
pid -1 (every process), a `jclaw.sh` a shell runs after options of its own (`bash -x jclaw.sh stop`) or through
`source`, a `pkill` option after the pattern, which GNU's option ordering accepts on Linux, and a path to the fork
that a program builds while it runs or reads from a file. Nor, on the operator's word (JF-1382), the ways into the fork
that only a deliberate writer takes: `env` options in a cluster (`-iS`) or a shortened `--split-string`; git steered
through `HOME`, `XDG_CONFIG_HOME`, `GIT_PROXY_COMMAND`, `LESSOPEN` or a file the line `source`s; and an interpreter
the guard does not list, such as `tclsh` or `Rscript`, or a program `awk -f` or `sed -f` reads. If the guard itself
fails, the hook refuses only calls that mention what it guards, and the ref layer refuses the push.

## upgrade-rehearsal.sh

```bash
bin/upgrade-rehearsal.sh dist/jclaw-bundle.zip   # as the candidate build's Upgrade Rehearsal stage runs it
```

The test database is created fresh for every run (`%test.jpa.ddl=create`), so the suite never applies a schema
change to populated rows, which is where a new NOT NULL column without `@ColumnDefault` fails. Every candidate
build therefore upgrades a populated install, the way users upgrade (JF-450):

1. **The last published release.** It downloads that GitHub Release's `jclaw-bundle.zip` and `install.sh` with `gh`
   and checks both against the release's `SHA256SUMS`.
2. **Its install, booted.** The release's own `install.sh` installs the bundle into a scratch directory, as it does
   for users, and the script starts it on the first free port from 19400. `install.sh` writes `.jclaw-manifest`, the
   hash of the `conf/application.conf` it installed, and the upgrade replaces a conf whose hash still matches it with
   the candidate's. Without the manifest, the upgrade would keep the release's conf as the operator's, and the
   candidate would run on it. `install.sh` runs on the Java Play would pick rather than downloading a JRE, and
   answers no to every question, so on Linux it never installs `bubblewrap` with `sudo`. The `jclaw` command and the
   shell completion it writes stay in the scratch directory.
3. **Invented data, never a copy of the live instance's.** It sets an admin password, made up for the run and never
   printed, then creates:
   - an agent, a prompt and a config key, through the release's own API;
   - three conversations, each opened with `/new` and holding two chat turns. A stand-in OpenAI-compatible provider,
     a Python server the script starts on loopback, answers each turn with fixed text. So the turns run through the
     release's own chat code, and nothing sweeps them away afterwards, as the load test's cleanup would.

   What the API reads back of all of it is the snapshot.
4. **The release's own upgrade.** That release's `jclaw.sh upgrade` installs the candidate's bundle, through
   `JCLAW_UPGRADE_ASSET_URL`. It stops the install, backs up the database, swaps the tree and boots the candidate,
   rolling back if the candidate does not answer. The installed `jclaw.sh` must then be the candidate's, so the swap
   is proven even when the two carry the same version. So must `conf/application.conf`, since nothing edited the
   release's.
5. **The checks.** The candidate must report its version on `/api/status`. Its boot must log no failed schema
   change: Hibernate logs one and boots on regardless. The snapshot must read back unchanged. No file the release's
   zip shipped and the candidate's does not may be left in the install, unchanged, outside the operator's folders
   (JF-522): the upgrade leaves it out, or the candidate's first start removes it after an upgrade from a release
   that recorded no file list.

A failure names the step and the evidence: the log line of a failed schema change, else the failed boot's first
error, or the difference in what read back. The scratch install, its processes and the stand-in provider go when the
script exits. `JCLAW_REHEARSAL_REPO` names another repository to take the release from.

It took 36 s on the Jenkins host on 2026-11-16, upgrading v1.0.19 to candidate #1424's bundle: 25 s to download, boot
and seed, and 11 s to upgrade. A bundle with a planted `@Column(nullable = false)` and no default failed it, naming
`Error executing DDL "alter table if exists agent add column … not null" … NULL not allowed`.

### The large leg

```bash
bin/upgrade-rehearsal.sh --large dist/jclaw-bundle.zip   # as the Large Upgrade Rehearsal stage runs it
```

Three conversations hide startup work whose cost grows with an install's history. JF-892's backfill took
milliseconds on them, so v1.1.1 to v1.1.3 passed the rehearsal above, yet it took 17 min 59 s on 400,000 messages
and rolled back a real install, because `jclaw.sh` then gave every start 120 s to answer. The first start after an
upgrade now has 240 s (JF-977). The large leg upgrades that history (JF-898):

1. **The oldest release GitHub still lists.** Not the last release, so the upgrade runs every one-time startup step
   the releases since then added. Not a pinned one either: the RELEASE build's cleanup keeps only the five newest
   Releases, and deleted v1.0.37's under the leg, which pinned it until JF-1039. The oldest by creation time, the
   order the cleanup prunes by, is the one it deletes last; drafts and prereleases are skipped.
   `JCLAW_REHEARSAL_LARGE_BASE` names another release. Installed as above, it boots once, which creates the schema
   and the main agent, and stops.
2. **A long-used install's data.** `upgrade-rehearsal-seed.sql` runs through H2's `RunScript`, with the Java Play
   would pick. It writes JF-892's history: 4,000 conversations of the main agent, one in five Telegram, and 400,000
   messages of the sizes real turns store. Beside it, it writes what such an install gathers, in the proportions an
   install measured on 2026-12-08 kept beside its messages:
   - 800,000 events, 340,000 latency samples, and 2.6 million compression metrics with their hourly rollup (about
     58,000 groups), which counts each metric once, as a live install's does;
   - 8,500 memories, 300 finished tasks with ten runs of eight messages each, 700 compactions and 700 subagent runs.

   Every time falls in the last 5 days, inside each retention window. Every run writes the data afresh, so no
   database is stored or cached.
3. **The release's own upgrade**, as in the small leg, on ports from 19450, so the two legs can run side by side.
4. **The checks.** First those of the small leg. Then the candidate's API must serve seeded conversation 1000001's 100
   rows exactly as the seed wrote them. Once the candidate stops, its database must hold every seeded conversation,
   message, memory, task, task run and its messages, compaction and subagent run, and the same characters of message
   text. The events and metrics are only reported, since the release's own retention and rollup jobs may thin them.

The proportions are one heavy operator's: 755,000 of that install's 761,000 compression metrics were its main agent's,
8 for each of its messages, where a customer-service agent on it wrote 0.5. The seeded tables a release has not
changed since the base add disk and seed time, but no schema work.

The SQL writes past the search index, so the candidate also rebuilds every search scope from the database, as a
real install does only after a hard kill left its index short, or once its index was deleted or its codec changed.
The leg therefore tests the worst first boot after an upgrade, not the usual one. Since JF-900 only the memories are
indexed before JClaw answers; the real start rebuilds the rest after it, and the AOT training boot none of it. The leg
waits up to 10 min for that rebuild to end, so that stopping the candidate does not cut it short.

The seed must leave nothing a live install never holds. An early seed's rollup was 10,000 events short of its
metrics, so the first boot rebuilt the rollup in 2.6 million groups beside the search rebuild's 400,000 messages,
and ran out of its 2 GB heap (2026-12-08; the heap dump's histogram showed both). The leg now refuses a seed whose
rollup does not count each metric once. The search rebuild's own share is JF-899.

It fails when the search index's rebuild fails or does not end in those 10 min, and at the upgrade step on two
counts:
- **A start that does not answer in 240 s**, naming the rollback.
- **A failed AOT training boot**, quoting its last lines. `jclaw.sh` starts on without the cache when that boot
  dies, and the real start then redoes its one-time work inside its own limit: a run that ran out of heap there
  still passed, at 121 s.

The last line prints each boot's time, with its schema and startup-job shares from Play's `Started in` line. An
earlier one prints the real start's time, how long the search index's rebuild took after it, and their sum, about what a
start that waits for the rebuild takes, as every start did before JF-900.
The leg needs about 10.4 GB of scratch at its peak (measured): the 3.5 GB database, H2's table copy within it, and
the upgrade's backup of it.

Measured on this Mac on 2026-12-09, before JF-900, in two runs upgrading v1.0.37 to `main`, which opens H2 with a 64 MB
page cache:
- **The seed** took 59 s and 51 s, and left 3.5 GB on disk.
- **The upgrade** took 65 s and 72 s.
  - The first boot after it, the AOT training boot, took 38.8 s and 47.7 s of the 120 s it is allowed: 22.9 s and
    31.6 s of schema work, and 14.6 s of startup jobs each time. The search rebuild of 433,500 rows took 13.4 s and
    13.5 s of those jobs.
  - Its heap peaked at 1,582 MB and 940 MB of 2 GB. One minor collection late in the schema work made the first
    figure, and two runs with a 16 MB cache peaked at 938 MB and 934 MB, so the peak varies between runs more than
    with the cache.
  - The real start then took 2.2 s.
- **The whole leg** took 124 s and 123 s.

v1.1.3 fails the leg at the upgrade step: its start runs JF-892's backfill, which took 17 min 59 s on 400,000 messages,
so it does not answer within the 120 s its own `jclaw.sh` gives it, and is rolled back to 1.0.37.

| Code | Meaning |
| --- | --- |
| 0 | The release upgraded to the candidate and read back everything it stored |
| 1 | A step failed, named with its evidence |
| 2 | Not given a bundle that exists |


## retired-release-files.mjs

```bash
node bin/retired-release-files.mjs           # rewrite conf/retired-release-files.tsv
node bin/retired-release-files.mjs --check   # exit 1 when it is stale
```

Every release zip carries `release-files.tsv`, each file it ships with its sha256, which
`gradle/release-files.gradle.kts` writes after `playBundle` and `playDist`. An upgrade reads the installed copy and
leaves out a file the old release shipped, the new one does not, and the operator never changed (JF-522). Releases up
to v1.0.23 carried no list, and the upgrade from one is run by that release's own `jclaw.sh`, which carries
everything. So the newer release's first start removes those leftovers itself, against this table: every content a
release up to v1.0.23 shipped at a path this tree no longer ships, `path<TAB>sha256`.

It reads each `v*` tag up to v1.0.23, applies that tag's own `.distignore` the way the packager does, and leaves out
what an upgrade replaces wholesale (`precompiled/`, `lib/`, `framework/`, `modules/`, `public/spa/`) and the operator's
folders (`workspace/`, `data/`, `logs/`, `certs/`, `tmp/`, a skill's `credentials/`), which `jclaw.sh` never removes
either. A path the index ships stays out. Rerun it when a commit stops shipping a file v1.0.23 shipped:
`retired-release-files.test.mjs` fails until then, naming the file.

Exit 0 wrote the table or found it current, exit 1 `--check` found it stale, exit 2 git failed or the clone has no
`v*` tag up to v1.0.23.

## third-party-outside-bundle.mjs

```bash
node bin/third-party-outside-bundle.mjs                      # rewrite gradle/third-party-outside-bundle.json, every section
node bin/third-party-outside-bundle.mjs --only sidecars      # one or more of sidecars, image, playwright, sherpa; the rest kept
node bin/third-party-outside-bundle.mjs --only image --image ghcr.io/tsukhani/jclaw:v1.0.37
node bin/third-party-outside-bundle.mjs --check              # offline: exit 1 when the file is malformed or out of step
```

`THIRD-PARTY-NOTICES.md` covers the release bundle. What an install adds outside it is copyleft where it must be, and
the notices list it apart, in sections marked not in the release bundle (JF-519, JF-594), from this inventory, which
`./gradlew thirdPartyNotices` reads offline. Its four sections each rewrite their own components:

- `sidecars`: `uv lock --refresh` on a copy of each sidecar's `pyproject.toml` (every directory under `sidecar/` that
  has one, as `thirdPartyNotices` finds them), and `uv lock --script --refresh` on a copy of each script with a PEP 723
  block. The sidecars commit no lock and each machine resolves its own on first
  start, so this is uv's universal resolution on the day it runs, not what this Mac has installed. Each package's
  license comes from PyPI's JSON metadata (License-Expression, then License, then classifiers), else from the license
  file its wheel or sdist ships, else from `RECORDED_LICENSES`; a git package's from its `pyproject.toml` or the
  repository's license file. The macOS arm64 and Linux x86_64 wheels of every locked version are read through HTTP
  range requests of their zip directory, never downloaded whole, and each native library or program they carry is
  matched against `BINARIES`: a package's own code, or a library under a license of its own, which becomes a
  `bundled-binary`. An FFmpeg build's license is read from the binary itself.
- `image`: the published image, both platforms, copied out of a created container that never starts (Ubuntu 26.04's
  `tar` fails under amd64 emulation). Each package's license is its `/usr/share/doc/<pkg>/copyright`'s `Files: *`
  stanza, the other stanzas' licenses kept apart; a free-form file is read by hand into `IMAGE_LICENSES`. The packages
  FFmpeg's source builds take the license `libavutil` reports. Each package records how the image came by it
  (`installedAs`: the Ubuntu `base`, `named` by the image's build, or a `dependency` of the named ones in
  `dependencyOf`), from the image's history and apt's records.
- `playwright`: the ffmpeg revision the locked Playwright driver pins, read from Playwright's CDN for both macOS
  platforms, Windows and both Linux platforms the image runs on, and the builds in this machine's Playwright cache run
  with `-L`.
- `sherpa`: the sherpa-onnx native library the JVM-native speech engine and the voice detector download on first use,
  at the version `SherpaNative.VERSION` names, read from its GitHub release for macOS arm64 and both Linux platforms;
  its JNI library counts as carrying eSpeak NG when it holds eSpeak NG's internal functions and data-table names
  (JF-1097). The voices `TtsJvmEngine` downloads carry eSpeak NG's data; they are too large to read through ranges, so
  the run checks only an extracted copy this clone holds under `data/tts-models/sherpa/`.

A component is `copyleftOnly` when every way to take its license includes a GPL, LGPL or AGPL license, any version,
with or without an exception. The inventory records facts only: why JClaw puts a copyleft-only component in place is
written by hand under `copyleftOutsideBundle` in `gradle/third-party-licenses.json`, which `thirdPartyNotices` matches
by name and by use (`usedBy`: "the tts sidecar", "the browser tool", "the JVM-native speech engine", "the Docker image's
Ubuntu base", "the Docker image, for ffmpeg"), so a new copyleft-only component, or a new use of one, fails the task until a reason covers it. A
sidecar package records the declared dependencies that pull it in (`dependencyOf`), which is what a reason cites. Each
environment's `declares` keeps its requirements as written and its `settings` the other lines uv resolves by
(`requires-python`, and the `[tool.uv]` tables, a git source among them, extras and dependency groups), and the task
fails when a sidecar's `pyproject.toml` or PEP 723 block declares or sets anything else, spacing aside, until this tool
runs again. The file's shape:

```json
{
  "comment": "...", "copyleftRule": "...",
  "sources": { "sidecars": { "resolved": "2026-12-03", "resolver": "uv 0.9.9", "environments": { "tts/synth.py": { "declares": ["soundfile>=0.12"], "settings": ["requires-python = \">=3.10,<3.13\""], "packages": 174 } } },
               "image": { "read": "2026-12-03", "ref": "ghcr.io/tsukhani/jclaw:v1.0.36", "os": "Ubuntu 26.04.1 LTS", "platforms": { "linux/amd64": "sha256:..." } },
               "playwright": { "read": "2026-12-03", "driver": "1.65.1", "revision": "1013" } },
  "components": [
    { "kind": "sidecar-package | bundled-binary | image-package | first-use-download", "name": "...", "versions": ["..."],
      "license": "SPDX-style expression", "licenseFrom": "where it was read", "source": "URL", "usedBy": ["tts"],
      "install": "how it gets onto an install", "copyleftOnly": true,
      "dependencyOf": ["sidecar-package: the declared dependencies that pull it in; image-package: the named packages"],
      "installedAs": "image-package: base | named | dependency",
      "bundledIn": ["bundled-binary: package version"], "files": ["bundled-binary: package version: path"],
      "otherLicenses": ["image-package: other copyright stanzas"], "platforms": ["image-package on one platform only"], "note": "..." }
  ]
}
```

`third-party-outside-bundle.test.mjs` fails when a sidecar declares other dependencies or settings, or gains a script,
than the inventory resolved, when a component has no license or carries a reason, and when the file differs from what
the tool renders; `thirdPartyNotices` fails on the same declarations and settings, on a component with no license, on a
copyleft-only one no recorded reason covers, and on a `copyleftOnly` its own GPL-family rule reads otherwise. Rerun the
tool after changing a sidecar's dependencies or settings and after a release publishes a new image, then write a reason
for each copyleft-only component or use the task names.
A run that finds a native file `BINARIES` does not name, a free-form copyright file `IMAGE_LICENSES` does not, or a
package with no license still writes the file, and lists each under `needs a look`.

Exit 0 wrote the file or `--check` found it valid, exit 1 something needs a look or `--check` found a problem, exit 2
uv, docker or a network call failed.

## secret-scan-range.mjs

```bash
node bin/secret-scan-range.mjs range                  # v1.0.30 15: the last release's tag and the commits after it
node bin/secret-scan-range.mjs lines -P '<pattern>'   # each line the range added that the pattern matches
node bin/secret-scan-range.mjs lines -F '<string>' bin docs   # a fixed string, under those paths only
node bin/secret-scan-range.mjs messages               # the range's commit messages, each line behind its short sha
```

`/secret-scan` with no argument reads what a release would publish: every commit after the newest `v*` tag reachable
from `HEAD`, since `/deploy` tags each version it ships, and those commits' messages, the release notes among them.
`lines` greps every commit in that range and the tag itself, every tracked file but `.claude/commands/secret-scan.md`
(which documents the patterns), and prints `<sha>:<path>:<line>:<text>` for each path and text the tag did not hold,
once, with the newest commit that holds it. A line the range moved is left out; a line it added and deleted again is
kept, with the commit that still holds it. `messages` leaves out the `Co-Authored-By:` trailers, whose `noreply@`
address would match the email pattern on every commit.

It is a script, not shell in the command, because a command run with arguments has each dollar sign followed by a
digit in its text replaced by an argument's word, which garbled the `awk` filters it replaces when `/release-check`
ran the scan.

Exit 0 printed what it found, which may be nothing. Exit 2 means a malformed command line, or a git that failed, such
as an invalid pattern or a checkout with no `v*` tag, so a pass that could not run never reads as a clean one.

## transcription-smoke.mjs

```bash
node bin/transcription-smoke.mjs bin/fixtures/speech-smoke.wav                  # the worker from this checkout
node bin/transcription-smoke.mjs clip.wav --audio-as /tmp/clip.wav -- <command>  # a worker elsewhere, e.g. in a container
```

The candidate pipeline's Transcription Smoke stage runs it (JF-1510). Nothing else in a candidate transcribes, so when
PyAV 19 broke every Linux transcription it shipped unnoticed for three months (JF-1506). It starts
`uv run -q --script sidecar/asr/transcribe.py --worker` from the checkout, the command the speech sidecar runs, waits
for the worker's ready line, sends one request for the clip with the `small` model (`--model` picks another), and
checks that the transcript holds the clip's key words, which a transcription should neither miss nor spell another
way. After `--`, a different worker command replaces that one, and `--audio-as` is the clip's path as that worker sees
it. A first run provisions the worker's environment and downloads the model, so each wait is bounded at 15 minutes.

Exit 0 printed the transcript. Exit 1 means the worker did not start, exited, printed something other than its
protocol, ran out its bound, answered an error, or returned a transcript missing a key word, and the line says which.
Exit 2 means a malformed command line.
