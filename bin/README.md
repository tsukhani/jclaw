# bin/

Developer tooling that is neither Java nor frontend, so it lives outside both build
trees. Nothing here ships in a `play dist` tarball.

| Entry | What it is |
| --- | --- |
| `diagnostics.mjs` | Build and test failures as one JSON array — see below |
| `diagnostics.test.mjs` | Its parser tests: `node --test bin/diagnostics.test.mjs` |
| `select-tests.mjs` | The backend test classes a change can reach, for the pre-push hook and the software factory's gate, and those only this Mac tests, for `/release-check` — see below |
| `select-tests.test.mjs` | Its tests: `node --test bin/select-tests.test.mjs` |
| `land-checks.mjs` | What `./jclaw.sh land` asks of a branch besides `check` and `check-arch`: its own tests, Sonar, and the software factory's checks — see below |
| `land-checks.test.mjs` | Its tests: `node --test bin/land-checks.test.mjs`; the landing's use of it is tested in `LandCommandScriptTest` |
| `factory-inputs.mjs` | The files the software factory's own checks read, a change to which has `./jclaw.sh land` run them: `land-checks.mjs` below |
| `frontend-inputs.mjs` | Whether a change touches an input of the frontend's checks, for the pre-push hook, `./jclaw.sh land` and the software factory — see below |
| `frontend-inputs.test.mjs` | Its tests: `node --test bin/frontend-inputs.test.mjs` |
| `policy-guard.mjs` | Enforces AGENTS.md's Policy block for Claude Code, Codex and `.githooks/pre-push` — see below |
| `policy-guard.test.mjs` | Its tests: `node --test bin/policy-guard.test.mjs` |
| `candidate-keep.mjs` | Un-keeps the green `/release-check` candidate builds no release will publish — see below |
| `candidate-keep.test.mjs` | Its tests: `node --test bin/candidate-keep.test.mjs` |
| `candidate-registry.mjs` | Deletes from the Jenkins host's candidate registry the images of builds no longer kept — see below |
| `candidate-registry.test.mjs` | Its tests: `node --test bin/candidate-registry.test.mjs` |
| `candidate-vouch.mjs` | Whether a green `/release-check` candidate build tested a commit, for `.githooks/pre-push` — see below |
| `candidate-vouch.test.mjs` | Its tests, the hook's candidate skip among them: `node --test bin/candidate-vouch.test.mjs` |
| `release-checked.mjs` | Records the commit `/release-check`'s step 9 passed the fast checks and the `bin/` tests on, and tells `.githooks/pre-push` whether a pushed commit is one — see below |
| `release-checked.test.mjs` | Its tests: `node --test bin/release-checked.test.mjs`; the hook's use of it is tested in `candidate-vouch.test.mjs` |
| `candidate-builds.mjs` | The green and the kept candidate builds, read from the build records on the Jenkins host, for the Jenkinsfile — see below |
| `candidate-builds.test.mjs` | Its tests: `node --test bin/candidate-builds.test.mjs` |
| `candidate-job.mjs` | Creates or updates the `JClaw-candidate` Jenkins job from the `JClaw` job's config — see below |
| `candidate-job.test.mjs` | Its tests: `node --test bin/candidate-job.test.mjs` |
| `candidate-rc.mjs` | The rc number `/release-check` names its next candidate branch with — see below |
| `candidate-rc.test.mjs` | Its tests: `node --test bin/candidate-rc.test.mjs` |
| `candidate-previous.mjs` | Whether a `/release-check` run is a second candidate, following its version's red one, and what it can take from it; and whether a candidate's Mac run passed, for `/deploy` — see below |
| `candidate-previous.test.mjs` | Its tests, each fallback to the full path among them: `node --test bin/candidate-previous.test.mjs` |
| `test-class-times.mjs` | How each backend test class's time in a release's candidate compares with earlier releases', for `/deploy`, and the slowest classes, for `/test-profile` — see below |
| `test-class-times.test.mjs` | Its tests, against a stub Jenkins: `node --test bin/test-class-times.test.mjs` |
| `flaky-report.mjs` | The tests that failed in one candidate build and passed in another with no change that reaches them, and a Bug summary for each that did so twice — see below |
| `flaky-report.test.mjs`, `flaky-report.fixture.json` | Its tests, and the test results of six recorded candidates they read: `node --test bin/flaky-report.test.mjs` |
| `jenkins-results.mjs` | The one reader of a Jenkins job's builds and test results, for the scripts that judge them — see below |
| `jenkins-results.test.mjs` | Its tests: `node --test bin/jenkins-results.test.mjs` |
| `jenkins-stub.mjs` | The local Jenkins those scripts' tests read instead of the real one |
| `test-profile.mjs` | Where named or slow test classes spend their CPU, from async-profiler in one test JVM, for `/test-profile` — see below |
| `test-profile.test.mjs` | Its tests, its refusals among them: `node --test bin/test-profile.test.mjs` |
| `other-test-runs.mjs` | The warning the Gradle test task prints when it starts beside another checkout's full suite or a pre-push hook, which it names; it reads `ps` once (about 0.1 s) and never waits, stops anything or fails |
| `other-test-runs.test.mjs` | Its tests: `node --test bin/other-test-runs.test.mjs` |
| `audit-args.test.mjs` | Tests of `/test-audit`'s planner (`.claude/audit/test-plan.mjs`) and of how the four audit workflows read their args: `node --test bin/audit-args.test.mjs` |
| `session-tokens.mjs` | Where a Claude Code session's tokens went, read from its transcript, for `/agent-setup-audit` and `/session-retro` — see below |
| `session-tokens.test.mjs` | Its tests: `node --test bin/session-tokens.test.mjs` |
| `jira-release.mjs` | Records a release in Jira for `/deploy`: the tickets it ships, the release as their Fix Version, Done; closes a ticket no commit names, audits which are out of step, gives tickets their story points, moves one to In Progress or Review, and lists the checks the shipped tickets leave unverified — see below |
| `jira-release.test.mjs` | Its tests: `node --test bin/jira-release.test.mjs` |
| `playwright-chromium.mjs` | Whether the Chromium build the Java Playwright pins is installed, for `./jclaw.sh test`'s live-browser gate — see below |
| `playwright-chromium.test.mjs` | Its tests, the gate's lines among them: `node --test bin/playwright-chromium.test.mjs` |
| `ghcr-prune.mjs` | Deletes the GHCR package versions no listed Release needs, in a release build's cleanup — see below |
| `ghcr-prune.test.mjs` | Its tests: `node --test bin/ghcr-prune.test.mjs` |
| `retired-release-files.mjs` | Writes `conf/retired-release-files.tsv`, what releases up to v1.0.23 shipped at paths this tree no longer ships — see below |
| `retired-release-files.test.mjs` | Its tests, a stale table among them: `node --test bin/retired-release-files.test.mjs` |
| `secret-scan-range.mjs` | The lines a pattern matches that the commits since the last release, or since a commit given, added, and those commits' messages, for `/secret-scan` — see below |
| `secret-scan-range.test.mjs` | Its tests, a pattern the release matched nothing for among them: `node --test bin/secret-scan-range.test.mjs` |
| `sonar-java-rules.mjs` | Names each of Sonar's own Java rules that is off, or that Sonar removed, and has no reason written down, for `/sonar-audit` — see below |
| `sonar-java-rules.test.mjs` | Its tests: `node --test bin/sonar-java-rules.test.mjs` |
| `third-party-outside-bundle.mjs` | Writes `gradle/third-party-outside-bundle.json`, the licenses of what an install puts in place outside the release bundle — see below |
| `third-party-outside-bundle.test.mjs` | Its tests, the committed inventory's checks among them: `node --test bin/third-party-outside-bundle.test.mjs` |
| `sbom.mjs` | Writes the release's component list, a CycloneDX SBOM, and names each jar of a zip it lacks, for the Package stage — see below |
| `sbom.test.mjs` | Its tests, the Package stage's lines among them: `node --test bin/sbom.test.mjs` |
| `cbom.mjs` | Writes the release's cryptography list, a CycloneDX CBOM, for the Package stage — see below |
| `cbom.test.mjs` | Its tests, the Package stage's step among them: `node --test bin/cbom.test.mjs` |
| `bom-page.mjs` | Shows either list as one web page that loads nothing — see `cbom.mjs` below |
| `bom-page.test.mjs` | Its tests: `node --test bin/bom-page.test.mjs` |
| `transcription-smoke.mjs` | Transcribes a speech clip with the transcription worker, provisioned as a sidecar provisions it, for the candidate pipeline — see below |
| `transcription-smoke.test.mjs`, `fixtures/speech-smoke.wav` | Its tests, against a stand-in worker, and the clip the pipeline transcribes: `node --test bin/transcription-smoke.test.mjs` |
| `eslint.config.mjs` | ESLint's recommended rules for these scripts, which `./jclaw.sh check` runs; it loads ESLint from `frontend/`'s dependencies |
| `llms-full.mjs` | Writes the gitignored `docs/user-guide/llms-full.txt`, the guide's `llms.txt` followed by every page it lists: `node bin/llms-full.mjs`. Tested in `frontend/test/llms-txt.test.ts` |
| `jacocoagent.jar`, `jacococli.jar` | JaCoCo: the agent records the backend tests' coverage, and Jenkins renders its report for SonarQube |
| `sign-release.sh` | Signs `SHA256SUMS` and `IMAGE_DIGEST` in the Release stage, each with the P-256 and the P-384 release key |
| `upgrade-rehearsal.sh` | A candidate's upgrade rehearsals: the last release, seeded, upgraded to the candidate's bundle, and with `--large` the oldest release GitHub still lists, holding 400,000 messages (`upgrade-rehearsal-seed.sql`) — see below |
| `upgrade-rehearsal.test.mjs` | Its tests, of how it installs the release, up to the release's first start: `node --test bin/upgrade-rehearsal.test.mjs` |
| `openrewrite.sh`, `openrewrite.init.gradle.kts` | OpenRewrite's Java recipes over `app/` and `test/`, and the versions and recipes it runs — see below |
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
node bin/select-tests.mjs --mac                    # the classes only this Mac tests, whatever the change
node bin/select-tests.mjs --gradle                 # the selection as Gradle's options, one --tests <Class> a line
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
  - every test class within `--depth` hops (default 2; the factory's gate asks for 1) above a changed `app/` or `test/` class;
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

`--gradle` prints the selection as `./gradlew test` takes it, one `--tests <Class>` a line, or `ALL` or `NONE` as
above. The factory's gate runs it as the `select` of `.software-factory.json`. It names a test class the change deletes
too, which the gate needs in order to run it on `main`.

`--rules` prints the rule checks alone, for `./jclaw.sh check-arch`, and needs no compiled classes.

`--mac` prints, whatever the change, the classes only this Mac tests, for `/release-check`'s Mac run, since Jenkins
runs every class on Linux (JF-1585); `--json` gives each one's reason. A class is in the set when:

- its source reads `JCLAW_PLAYWRIGHT_TEST` as the string `"JCLAW_PLAYWRIGHT_TEST"`: the live-browser classes, which
  skip where it is unset, as on Jenkins;
- its source branches on the OS: `@EnabledOnOs`, `@DisabledOnOs`, `OS.<NAME>.isCurrentOs()`, `OS.current()`, an
  `assumeTrue` or `assumeFalse` whose message names macOS or a Mac, or a read of `System.getProperty("os.name")` that
  is not only an argument of `.formatted` or `String.format`, which prints the OS rather than acting on it;
- its source depends on whether the disk ignores letter case, as a Mac's does and Jenkins' does not: it names a helper
  `ignoresLetterCase`, or has an `assumeTrue` or `assumeFalse` whose message says "letter case", "case-sensitive" or
  "case-insensitive" (JF-44). Name a new probe of the disk so, or word its assumption so;
- it depends directly, by the jdeps graph, on an `app/` class that reads `os.name` to act on it. Within two hops, 432
  of the 1,127 classes depended on one, against 63 directly (2026-12-27).

A class whose OS-specific behaviour names neither an OS nor letter case, such as one relying on a path only macOS has,
is outside the set: a macOS-only failure there shows only in a Mac run that includes that class, such as the tests of
the ticket that changes it, a risk the 2026-12-27 agent-setup audit judged medium-low. On 2026-12-27 the set was 70 of
1,127 classes: 5 live-browser, 30 branching on the OS, 35 through an `app/` class that reads it. On 2027-01-01 it was
96 of 1,188, and of the 41 classes in which a Jenkins run of `main` skipped a test it left out three, which skip for
what a Mac may lack too: the built SPA, scanner API keys and downloaded image weights.

Exit 0 printed a selection; exit 2 means there were no compiled classes, or git or jdeps failed.

## frontend-inputs.mjs

```bash
node bin/frontend-inputs.mjs main      # ALL when main...HEAD touches an input of the frontend's checks, NONE when not
node bin/frontend-inputs.mjs --list    # the inputs, on one line
```

It holds the one list of what those checks depend on: `frontend/`, `docs/user-guide/`, `bin/llms-full.mjs` and
`chrome-extension/`. The pre-push hook reads the list; `./jclaw.sh land` and the software factory's gate ask
about a change. Its test fails when a file under `frontend/` imports one from outside it that the list leaves out. Exit 2
means git could not compare the two, and every caller then runs the checks.

## land-checks.mjs

```bash
node bin/land-checks.mjs tests                      # the test classes the branch adds or changes, comma-separated
node bin/land-checks.mjs wait                       # returns once no full suite or pre-push hook runs elsewhere
node bin/land-checks.mjs factory                    # the software factory's own checks, when the branch changes a file they read
node bin/land-checks.mjs sonar                      # Sonar on the Java files the branch changes
node bin/land-checks.mjs sonar --accept java:S2160  # the same, letting one rule's issues through
```

`./jclaw.sh land` runs it in the branch's worktree, so that a failing test of the branch's own, a Sonar issue it
brings or a fault in the software factory stops the landing rather than turning `main` red (JF-1810). The branch is
`refs/heads/main...HEAD`.

- `tests` leaves out the rule checks, which `check-arch` runs whatever the change, and every other test the change can
  reach: for JF-1291 `select-tests.mjs` picked 748 classes, close to the whole suite. Jenkins runs those.
- `wait` says what it waits for, and exits 1 after 15 minutes.
- `factory` runs `pnpm run check` in `.sandcastle/`, once `run.sh --install-only` there has installed what it needs. It
  prints nothing and runs nothing unless the branch can turn one of those checks. It does when it changes a file they
  read, by the list in `factory-inputs.mjs`: a new test in `bin/` is not on it, since the gate's command finds that by
  itself. It also does when it deletes a file they need to be there, which is one that a check, `.software-factory.json`
  or the container's Dockerfile names, or the last one that an entry of `sensitivePaths` matched. The factory's
  `multi/settings.check.ts` fails when a check names a file to read that the list leaves out. `factory` waits first, as
  `wait` does. The pre-push hook and Jenkins do not run these checks. Their output is in `logs/land-factory.log`, and a
  failure prints the lines that name one.
- `sonar` needs the classes `check` compiled. It analyses into a project of its own, `abundent:jclaw-land-<time>-<pid>`,
  under the profile `JClaw Java`, and deletes the project afterwards. It also deletes those over an hour old, which a
  landing that was cut off left. Its address and token are the `sonarqube` MCP server's, from Claude Code's config.
- **What counts as new:** an issue `main` does not hold as open, accepted, false positive or reviewed hotspot. The new
  project shows each of those as open. They are matched within a file by the rule and the line's hash, then by the
  rule and the message, so a moved or edited line is still `main`'s. One in another file is `main`'s only when `main`'s
  own is no longer where it was: the branch changes or deletes that file, and the issue is not in it any more. Each of
  `main`'s answers for one.

| Exit code | Meaning |
|---|---|
| 0 | Nothing holds the landing |
| 1 | `sonar` names issues `main` does not have, a check of the `factory`'s failed, or the wait gave up |
| 2 | Wrong arguments |
| 3 | `sonar` could not check: no config or token, Sonar out of reach, or a failed analysis. The landing goes on |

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

## release-checked.mjs

```bash
node bin/release-checked.mjs record              # in /release-check's worktree, once step 9's checks have passed
node bin/release-checked.mjs check <full sha>    # prints "recorded 12 min ago" when a pass vouches for the commit
```

`/release-check`'s step 9 runs `./jclaw.sh check` and the `bin/` tests on the release commit, minutes before `/deploy`
pushes that commit, and the pre-push hook ran the same checks again on it (JF-1587). `record` writes the checkout's
`HEAD`, its tree and the time to `jclaw-release-checked.json` in `git rev-parse --git-common-dir`, which every worktree
of the clone shares, so the main checkout's hook reads what the release worktree wrote. It keeps the newest 20 passes
that still vouch. It refuses, exit 1, when `git status --porcelain` lists anything, since the checks then ran on a tree
that is not the commit's.

When a green candidate vouches for the pushed commit (`candidate-vouch.mjs`), the hook asks `check`, and skips the fast
checks and the `bin/` tests only on exit 0 with its `recorded …` line: a pass recorded for that very commit, whose tree
is the commit's tree, no more than 24 hours old, since the tools the checks run with can move in a day. Exit 1, with
the reason on stderr, means no such pass: none recorded, one for another commit or another tree, one older than a day or
later than now, or a record it cannot read. Exit 2 means a sha that is not a full one, a commit the clone lacks, or other
arguments. Anything but 0 runs the checks as before.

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
node bin/candidate-job.mjs --main [--apply]   # the same for JClaw-main, which builds main between releases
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
`candidate-vouch.mjs` does. `JClaw-main` is made the same way, checking out `refs/heads/main-build/${MAIN_BUILD}` with a
`MAIN_BUILD` parameter (JF-1620, § main-build.mjs). Exit 0 said what it did or would do; exit 2 means a malformed argument, a config without
the server, a refusal, or a `JClaw` config of another shape.

## main-build.mjs

```bash
node bin/main-build.mjs landed   # ./jclaw.sh land runs it once main has moved, and the AFK factory after a merge of its own
node bin/main-build.mjs check    # the AFK factory runs it before a merge of its own
node bin/main-build.mjs wait     # /release-check runs it before it writes the notes
```

It has Jenkins test `main` between releases, so a failing test or an open Sonar issue shows while its change is at hand:
all 8 releases from v1.1.13 to v1.1.20 had a red first candidate, 10 of their 14 red candidates on Sonar (JF-1620). The
`JClaw-main` job runs the release's Jenkinsfile with `MAIN_BUILD` set: Build, Test and Sonar, about 7 minutes, with
no zip, rehearsal, image or release. It is green only when Sonar shows 0 open issues, as a candidate is.

Its last stage runs `bin/openrewrite.sh` (JF-1433). What that finds leaves the build green, so it holds up no landing or
release: both commands print the files and recipes under a green verdict, or a line saying the check did not run to its
end, and exit as they would without it.

- `landed` prints the last finished build's verdict: green, or red with the failed tests, the open Sonar issues, the
  compile errors or the error that ended it. Then it starts a build of `main`'s HEAD, without waiting. It starts none when HEAD has its
  verdict, while `JClaw`, `JClaw-candidate` or `JClaw-main` runs or is queued, since they share a lock and one Sonar
  project, or while a release is under way: `/release-check`'s worktree exists, or the newest `Release vX.Y.Z` commit
  on `main` has no tag yet. A build of `main` then could leave an issue open that closes the release's own gate.
- `check` says whether the last finished build is red, by its number and its count of failed tests: the factory asks again
  at every poll, so it does not read the build's log. While that build is red and HEAD has no verdict, it starts a build of
  HEAD under `landed`'s conditions, since a fix that landed while Jenkins was busy would otherwise never turn `main` green
  here. An issue only marked in Sonar leaves the last build red: rebuild it in Jenkins, or land something.
- `wait` prints the verdict on HEAD, waiting up to an hour for its build and starting one when it has none. A build of
  an older commit is left to end first, at most about 7 minutes, rather than cancelled, since its verdict still counts.

To start a build it pushes HEAD by its full SHA to `main-build/<sha>` on `origin`, never `github`. The branch is created
once and never moved, so no push is forced. The push that makes the next one deletes it, or `/deploy` does once a
release contains it (JF-1650). `policy-guard.mjs`'s ref layer passes that push only for a commit on `main`, from the
main checkout, and its command layer refuses it typed by hand, because this script first reads the lines and messages of
every commit `origin` lacks for credentials: private keys and the token formats that are findings wherever they sit
(`/secret-scan`, Phase 2). A match stops the push and names the commit and the file, never the value; a value the commit
also removes from that file was there before and is left out, since the commit that brought it is on `origin` or is
named itself (JF-1632). `/secret-scan` still reads the whole range at the release, for what needs judgment.

**What a candidate is judged on does not change.** Sonar counts new code from the newest analysis of another version, so
after a build of `main` a candidate would be judged only on what landed after it (measured on a scratch project,
2026-12-27). Each build of `main` therefore pins the project's new-code period to the last release's own analysis, found
by its commit, and is analysed as version `main`, so it never takes a release's version mark.

| Exit | Meaning |
|---|---|
| 0 | `landed` said what it did; for `check`, the last finished build is green, or there is none; for `wait`, HEAD's build is green |
| 1 | For `check`, the last finished build is red, and for `wait`, HEAD's; for `landed` and `wait`, a credential stopped the push |
| 2 | Jenkins gave no verdict or could not be asked, git failed, or the argument is wrong; the reason goes to stderr |
| 3 | `landed` started no build of HEAD, since Jenkins or a release is busy: the AFK factory asks again at its next poll |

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

## candidate-previous.mjs

```bash
node bin/candidate-previous.mjs 1.1.20             # from the main checkout, before /release-check makes its release commit
node bin/candidate-previous.mjs mac v1.1.20-rc.4   # there too: whether that candidate's Mac run passed
```

A red candidate used to cost a whole `/release-check` again. The next candidate of the same version can start where
the red one ended, because the red one's notes, secret scan and Mac run already covered everything up to its base
(JF-1584). This script finds that candidate. Among the newest 30 `JClaw-candidate` builds, it takes the version's build
with the highest rc, by the name the build takes from its branch. Its release commit is the revision the build checked
out, which stays in this clone after `/release-check` step 14 deletes the branch. That commit's one parent is the
candidate's base, and its body is the notes. The run is a second candidate when:

- that build is finished, and red or without a Mac run shown to have passed;
- its release commit is `Release v<version>` over one parent;
- `HEAD` contains the base;
- no `v*` tag came after the base.

It reads Jenkins' URL and header as `candidate-vouch.mjs` does. Exit 0 prints the record:

```
previous v1.1.20-rc.1 #123 FAILURE
release <the release commit's full sha>
base <its parent's full sha>
fixes 1
notes reuse
mac narrow
- 5806ad03df14 leaves the notes: refactor: clear the Sonar findings of the v1.1.20 candidate
```

The fixes are the non-merge commits after the base, oldest first. `notes rewrite` replaces `notes reuse` when any of
them changes what the notes describe, and its line says why. The notes say what changed for a reader, and name the
ticket of each change they list, tests and tooling included, so a commit changes them when:

- its subject names a ticket the notes do not;
- its scope is `deps`;
- it is a `feat`, `fix`, `perf` or `revert` that changes a file outside the tests and the tooling: `test/`,
  `frontend/test/`, `frontend/tests/`, `bin/`, `docs/` other than `docs/user-guide/`, `.claude/`, `.githooks/`,
  `archunit_store/`, `AGENTS.md` and `CLAUDE.md`;
- its subject has no conventional type, or one not listed here.

A `sonar`-scoped commit, and a `refactor`, `test`, `style`, `docs`, `chore`, `ci` or `build` one, leaves them as they
are. `mac full: <why>` replaces `mac narrow` unless the candidate's Mac run passed.

A candidate is tested by its Jenkins build and by `/release-check`'s step 12 on this Mac, and is green only when both
passed (JF-1597). Step 12 writes its log to `logs/release-check-v<version>-rc.<N>.log` in the main checkout. The run
passed when that log holds `./jclaw.sh test`'s whole summary with no check FAILED, and shows the live-browser tests on
unless the summary says the backend was SKIPPED, as it does for a release no backend input changed. A green build whose
log is red, cut short or missing is followed as a red one: its notes were written and its secret scan passed before its
branch was pushed, so they stand whatever the Mac run did, and only that run starts over.

`mac <label>` answers that question for one candidate, from its log alone, for `/deploy`'s candidate preflight and
`/release-check`'s step 15. It prints one line, the log's path and the verdict. Exit 0 means the run passed; exit 1 that
it failed, did not finish, left the live-browser tests out or left no log; exit 2 a malformed label.

Given a version, exit 1 prints `full: <why>`, the full path: no candidate of the version among those builds, one still
building, a green one, one that recorded no commit, a release commit this clone lacks or of another shape, a base
`HEAD` no longer contains, or a release tagged after the base. Exit 2 means a malformed version, a config without the
jenkins server, a Jenkins that refused or is down, or a git that failed.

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

A class that only gained tests is not slower (JF-1688). The time of the tests a baseline did not run is taken off the
class's time before it is judged, and what is left, the class's setup included, must still pass the thresholds. A class
that passes them only with its new tests is listed apart, with how many it gained and what they take, and is flagged
once they take 15 s, as a new class is. On v1.2.0's candidate five classes were longer for that reason alone. A
parameterized test counts by how often it ran, and a renamed test counts as new. A build whose report names no tests is
compared by the classes' whole times.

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
- `jenkinsJson(jenkins, path)`: what Jenkins answers for a path, null when it has no such thing.
- `testReport(jenkins, job, number, { cases })`: a build's suites with their seconds, and with `cases` every test's
  status and failure message, about 3.5 MB a build. Null when Jenkins holds none.

`test-class-times.mjs`, `flaky-report.mjs` and `main-build.mjs` import it.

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

## jira-release.mjs

```bash
node bin/jira-release.mjs tickets v1.0.20 <REL>                    # JF-453 JF-462: the keys the range's subjects name
node bin/jira-release.mjs record v1.0.21 2026-11-17 "<description>" JF-453 JF-462
node bin/jira-release.mjs done v1.0.21 JF-453 JF-462               # each in Review with that Fix Version goes to Done
node bin/jira-release.mjs close JF-411 "Research complete."         # work done with no commit: the reason, then Done
node bin/jira-release.mjs drop JF-412 "Folded into JF-410."         # nothing delivered: close, then out of every count
node bin/jira-release.mjs audit                                    # the tickets out of step since the last v* tag
node bin/jira-release.mjs unverified v1.0.20 <REL>                 # the checks the range's tickets leave open; HEAD by default
node bin/jira-release.mjs estimate JF-238=1 JF-245=5               # story points, on 1, 2, 3, 5, 8 or 13
node bin/jira-release.mjs move JF-453 "In Progress"                # or Review, or To Do: one line, never Done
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

`unverified` lists what the tickets a range names leave unverified, for the one checklist ticket `/deploy` files per
release (JF-1583), and changes nothing. It reads each ticket's comments for the `h3. Unverified` heading that
[docs/agents/worktrees.md](../docs/agents/worktrees.md) fixes, at any level, in bold, in any case or with a colon, and
prints each bullet once under its ticket, with its nested bullets. Text under the heading that is no bullet is printed
too: only a bare `None.`, `Nothing.` or `N/A` means none is left. Below them come the bullets of a later `h3. Settled`,
each line elsewhere in the comments that says something was not verified, and the ticket's linked tickets that are not
Done. It never takes a check off its list because a comment calls it settled, since `/deploy` must read the evidence
that comment names. The last line names the tickets no comment of which has that heading, or has it with nothing under
it, and any whose comments Jira did not give in full: an agent reads those itself, so a forgotten heading hides nothing.
A ticket not in Review carries its status.

`estimate` gives each `<key>=<points>` ticket its story points, on the scale the project's estimates use (1, 2, 3, 5,
8, 13), through the board's estimation endpoint: Story Points is on no edit screen, so the Jira connection's update
cannot set it (JF-1415). It leaves an estimate already there, since re-estimating is the operator's call, and an epic,
whose stories carry its points. A Bug or Task takes points only once the field's context includes its type; until then
Jira's 400 is reported with its own words.

`move` takes a ticket to In Progress, Review or To Do, named in any case or by its JF transition id (21, 41 or 11),
by the transition Jira offers to that status, and prints one line: `<KEY>: <from> to <to>.`, or `<KEY>: already
<status>.` for a ticket already there (JF-1582). The Jira MCP's transition answers with the whole issue, about 2,000
tokens a move. It reads only the ticket's status, and it never takes one to Done, by name or by id 31: it names
`done`, `close` and `drop`, the ways there.

It calls Jira's REST API with the `JIRA_URL` and `JIRA_PERSONAL_TOKEN` of the `jira-confluence` MCP server in
`~/.claude.json` (`JCLAW_CLAUDE_JSON` names another file), so it holds no secret of its own, and it never prints the
token. That server's own create-version call fails on this Jira. Exit 0 did everything asked, listed what is
unverified, or found everything in step. Exit 1 is `close` or `drop` refusing, with Jira not asked, `audit` listing a
ticket, or `estimate` leaving one as it was. Exit 2 means a malformed argument, a `move` to Done, a range or branches
git cannot read, no `v*` tag for `audit` to start from, a config without the server, or a refusal from Jira, which
stops the run after the lines for what it did, except that `unverified` then prints no list at all.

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
- **a `git merge` of a ticket's branch** (`epic/<EPIC>/<type>/<KEY>` or `<type>/<KEY>`, for `story`, `bug` and `task`,
  with or without `refs/heads/`) in the shared main checkout, or in a directory a variable or an unresolved `cd` names:
  `./jclaw.sh land <branch>` lands one once `check` and `check-arch` pass on its tip (JF-1580). A merge of any other
  branch, such as `sonar-fixes` or the factory's `agent/jclaw-<KEY>`, and a merge in a worktree of one's own pass;
- **a Jira MCP move of a JF ticket to Done**: `jira_transition_issue`, and `jira_update_issue` through its
  `transition` or a `status` in its `fields` or `additional_fields`, which the MCP performs as a transition, may move
  one only to To Do (11), In Progress (21) or Review (41), by id or by name in any case; any other move is refused, so
  a renumbered workflow fails closed. The MCP parses `fields` with Python's `json`, which reads `NaN` and `Infinity`,
  so a string that does not parse here as an object and mentions a status counts as an unknown move. Done goes through
  `jira-release.mjs` (JF-504, JF-1581);
- **a forced `git branch`, `git checkout -B`, `git switch -C` or `git worktree add -B` that deletes or resets a
  ticket's branch**, anywhere: `-D`, `--delete --force` (down to `--d` and `--forc`), or `-d` with `-f`, in any order
  or cluster; `-f` setting a ticket's branch (its first name, not the start point); `-M`, `-C`, or `--move` or
  `--copy` (down to `--mo` and `--cop`) with `--force`, whose destination is one; and the branch `checkout -B`,
  `switch -C` or `--force-create`, and `worktree add -B` name, attached or in a cluster such as `-fB` (JF-1581). A name
  a variable, a substitution or `xargs` supplies, or one holding a brace, a glob or `@{`, counts as a ticket's. `-d`
  refuses a branch whose commits `main` does not hold, and `-m`, `-c`, `-b` and `switch -c` an existing name, so none
  are lost when `main` has moved under the session; those, and the forced forms on any other branch, pass.
  `git update-ref` moves or deletes a ref with no such check and is out of scope;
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
JF-471). A deletion also takes a branch named for its commit, the form before JF-471. The ref layer alone also passes the push
`main-build.mjs` makes: a commit on `main`, by its full SHA, from the main checkout on `main`, creating
`main-build/<that sha>` on `origin`, and that branch's deletion (JF-1620). `pre-push` runs no tests for a push of these
branches alone, since their Jenkins build runs the whole suite. The ref layer also requires a fast-forward of the remote's `main`, so a forced push cannot roll it
back. `/deploy` pushes by SHA, so a commit another session lands between its two pushes goes out in neither. `pre-push`
tests the checkout, so a named commit that is not HEAD passes only if it was already tested.

It reads flags, not text: a commit message or heredoc that mentions a refused flag passes. It judges HEAD when the call
starts, so `git commit … && git push` in one call is refused, and it fails closed on a `cd` it cannot resolve. It stops drift and accidents,
not an agent that writes a refused command into a script and runs it, though the ref layer still sees that script's push
unless it skips hooks. Not checked: a `sed` into a skill, Codex's `apply_patch` edits, `kill $(pgrep …)`, `kill` of
pid -1 (every process), a `jclaw.sh` a shell runs after options of its own (`bash -x jclaw.sh stop`) or through
`source`, a `pkill` option after the pattern, which GNU's option ordering accepts on Linux, and a path to the fork
that a program builds while it runs or reads from a file. Nor, by the operator's bar for the landing rule (JF-1580),
a ticket's branch landed other than by `git merge` of its name: by its commit id, through `pull`, `rebase` or
`reset`, or from inside a script. Nor, on the operator's word (JF-1382), the ways into the fork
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


## openrewrite.sh

```bash
bin/openrewrite.sh         # exit 1 when a recipe would change a file, naming the file and the recipe
bin/openrewrite.sh --fix   # makes the changes instead; commit them alone, since a rebase can then make them again
```

It runs the 17 recipes `openrewrite.init.gradle.kts` lists over `app/` and `test/`, without the vendored
`app/com/aspose/` (JF-1433). Only this command, which the build of `main` runs too (§ main-build.mjs), loads that
script, so no other build resolves OpenRewrite. The exact changes land in `build/reports/rewrite/rewrite.patch`. A dry
run took 59 to 69 s and 2.0 GB on this Mac, and 194 s when it compiled both trees first (2026-12-27). It finished with a
1.5 GB heap and ran out of memory with 1.25 GB, so raise the heap in the script once a run ends that way.

- Four recipes of JF-1331's list are left out, for the reasons the init script gives.
- `IfElseIfConstructToSwitch` ends a switch over a sealed type of JClaw's own with `case null, default`, which
  `SwitchCasesConformanceTest` refuses: list the cases by hand.
- `UseTryWithResources` drops the comments of the `finally` it removes, so read its changes before committing them.
- OpenRewrite publishes new releases only to a repository that needs an account (since 2026-08-26). The two pins are the
  newest set the public repositories hold whole; `renovate.json5` caps the plugin and says when to lift it.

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

## sbom.mjs

```bash
./gradlew playDist playBundle                                # its thirdPartyNotices writes build/shipped-components.json
node bin/sbom.mjs write dist/jclaw-sbom.cdx.json
node bin/sbom.mjs check dist/jclaw-sbom.cdx.json dist/jclaw-bundle.zip dist/jclaw.zip
```

`write` makes the CycloneDX 1.6 list a release publishes (JF-1199) from two files already kept: what
`thirdPartyNotices` gathered from the build, and the outside-bundle inventory. Each component has its license,
its version where it states one, and a purl where a package registry holds it. A `required` one is in the release bundle: the jars with their
SHA-256, the web interface's packages, the skills and files by other authors, and the Node.js inside Playwright's
driver. An `optional` one is added on the machine, its `jclaw:delivery` property saying how: the sidecars' Python
packages and the libraries inside their wheels, Chromium, the first-use downloads and the Java runtime.

What it cannot state exactly, it says or leaves out:

- The Python versions are uv's resolution on `jclaw:sidecarPackagesResolved`, the inventory's date. A machine resolves
  its own on first start.
- The installer takes the newest Java 25 of the day, so the Java runtime's version is `25`.
- A package that several sidecars take in several versions names them in `jclaw:usedBy` and has no edge, since the
  inventory does not say which takes which. `compositions` lists every component whose dependencies are unknown.
- The Docker image's Ubuntu packages are left out: the image is not a file of the release, and
  `gradle/third-party-outside-bundle.json` holds them.

The time and serial number come from the commit, so building a commit again gives the same ones. `check` matches jars
by file name and skips `precompiled/classes.jar`, JClaw's own classes.

Exit 0 wrote the list, or `check` found every jar in it; exit 1 `check` named one it lacks; exit 2 the arguments are
wrong. An input that is missing or changed shape throws, which also exits 1.

## cbom.mjs

```bash
# after sbom.mjs write; needs Docker, and the network once, for the scanner's image (740 MB)
node bin/cbom.mjs write dist/jclaw-bundle.zip dist/jclaw-sbom.cdx.json dist/jclaw-cbom.cdx.json
node bin/bom-page.mjs dist/jclaw-cbom.cdx.json dist/jclaw-cbom.html
```

`write` lists the cryptography a release uses (JF-1623), in about 36 seconds on a quiet Mac, from four sources:

- `cbomkit-action`, an open-source scanner, reads the files of `app/` that use cryptography. It treats a folder as a
  project only when it holds `src`, and otherwise exits 0 having read nothing, so `write` lays the files out that way
  and fails on an empty result.
- The calls it has no rule for, such as `KDF.getInstance` and `JcaContentSignerBuilder`, come from the source text, by
  the `UNSCANNED` table.
- The session cookie's signature and nginx's TLS versions come from `conf/`.
- The bundled libraries that do cryptography are those whose classes name the JDK's or Bouncy Castle's types for it.

Each asset has the places that use it and three properties: `jclaw:quantumVulnerable`, `jclaw:quantumReason` and
`jclaw:foundBy`. Algorithms carry their NIST security category where one is known.

- An AES key size is the class's own `KEY_BYTES`, since the scanner assumes 128 bits where a cipher's name gives none.
- The scanner's keys, salts and IVs are left out: it called a key pair a secret key and gave an app secret a made-up
  size.
- The sidecars' Python and the Play framework's own source are not scanned.

`CBOM lacks <file>:<line> <call>` names a call that neither the scanner nor the table knows: add it to `UNSCANNED`.
Move the scanner by changing `SCANNER`'s digest, then compare the new list with the last release's.

Exit 0 wrote the list, with or without such lines; exit 1 printed `CBOM not made:` and the reason, and wrote none;
exit 2 the arguments are wrong. `bom-page.mjs` takes either list and tells them apart by their content.

## secret-scan-range.mjs

```bash
node bin/secret-scan-range.mjs range                  # v1.0.30 15: the last release's tag and the commits after it
node bin/secret-scan-range.mjs lines -P '<pattern>'   # each line the range added that the pattern matches
node bin/secret-scan-range.mjs lines -F '<string>' bin docs   # a fixed string, under those paths only
node bin/secret-scan-range.mjs messages               # the range's commit messages, each line behind its short sha
node bin/secret-scan-range.mjs range --since <commit>   # <full sha> 3: that commit and the commits after it
```

`/secret-scan` with no argument reads what a release would publish: every commit after the newest `v*` tag reachable
from `HEAD`, since `/deploy` tags each version it ships, and those commits' messages, the release notes among them.
`lines` greps every commit in that range and the tag itself, every tracked file but `.claude/commands/secret-scan.md`
(which documents the patterns), and prints `<sha>:<path>:<line>:<text>` for each path and text the tag did not hold,
once, with the newest commit that holds it. A line the range moved is left out; a line it added and deleted again is
kept, with the commit that still holds it. `messages` leaves out the `Co-Authored-By:` trailers, whose `noreply@`
address would match the email pattern on every commit.

`--since <commit>`, right after the command, starts any of them at that commit instead of the tag. `/release-check`'s
second candidate passes the base of the red candidate before it, whose own scan covered every commit up to its release
commit (JF-1584). It must be a commit `HEAD` contains: any other would put in the range commits the release does not
publish.

It is a script, not shell in the command, because a command run with arguments has each dollar sign followed by a
digit in its text replaced by an argument's word, which garbled the `awk` filters it replaces when `/release-check`
ran the scan.

Exit 0 printed what it found, which may be nothing. Exit 2 means a malformed command line, or a git that failed, such
as an invalid pattern, a checkout with no `v*` tag or a `--since` commit `HEAD` does not contain, so a pass that could
not run never reads as a clean one.

## sonar-java-rules.mjs

```bash
node bin/sonar-java-rules.mjs   # All 124 Java rules that are off have a reason, and the 25 Sonar removed.
```

The quality profile `JClaw Java` is a copy with no parent, so a rule a Sonar upgrade brings stays off until someone
turns it on (JF-1436), and a rule an upgrade removes leaves the profile without a word: 18 did on 2026-11-19, the null
dereference and resource leak rules among them. This compares Sonar's own Java rules that are off there, deprecated ones
and templates left out, and the ones Sonar has removed, with `.claude/audit/sonar-java-rules-off.txt`, which gives a
reason for each. It prints one line for each rule that is off and not listed (`undecided`), for each removed one not
listed as removed (`removed by Sonar`), and for each listed one that is on or gone. It changes nothing in Sonar. `/sonar-audit`
runs it, never a release: `main` is judged by the rules that are on. It reads the sonarqube MCP server's address and
token from `~/.claude.json` (`JCLAW_CLAUDE_JSON` names another file), and a path as its argument reads another list.

Exit 0 means every such rule has a reason, 1 that it named some, and 2 that it could not tell: Sonar out of reach
or refusing, no such profile, or a line of the list with no reason.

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
