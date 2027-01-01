---
name: release-check
description: "Make the next signed release commit over main's HEAD and test it before /deploy ships it: Jenkins runs the suite and Sonar on a candidate branch while this Mac runs what Jenkins cannot and scans for secrets. /deploy runs it itself when needed."
category: Release
tags: [release, jenkins, sonar, deploy]
argument-hint: "[empty | patch | minor | major | x.y.z]"
---

**Release Check Workflow**

This command makes the release commit `/deploy` will ship and tests that exact commit while a failure still costs nothing. The commit is the signed `Release vX.Y.Z`, with the version bump and the release notes, made over `main`'s HEAD in a detached worktree, so `main` does not move. Jenkins runs Build, Test, Sonar and Package on it from a `candidate/v<version>-rc.<N>` branch, waits for the quality gate, and fails the build unless Sonar shows **0 open issues** (OPEN or CONFIRMED), the operator's bar for a GitHub Release. It then installs the last published release, seeds it with invented data, upgrades it to the commit's bundle and reads the data back (JF-450), and builds the commit's Docker image into a registry on the Jenkins host and boots it. A green candidate build is kept, because its zips and its image are exactly what a GitHub Release of this version publishes (JF-449). Meanwhile this Mac runs, on the same commit, the tests Jenkins cannot. `/deploy` then only fast-forwards `main` to the commit, pushes it and tags it (JF-448). When it finds no green candidate, `/deploy` runs these steps itself and goes straight on to ship the commit (JF-466). A failed check leaves `main` and both remotes as they were, and the next check uses the same version number. Use `/usr/bin/git` for every git invocation (per project convention).

**Arguments**

`$ARGUMENTS` names the version, with `application.version` in `conf/application.conf` as the base:

- *(empty)* → bump the **patch**: `1.0.0` → `1.0.1`. Each JF sprint is named after the minor release it ships (`v1.0` holds 1.0.1, 1.0.2, …; `v1.1` the 1.1.x releases), so the first release of a new sprint is checked with `minor`, and every later one in it with no argument.
- `patch` / `minor` / `major` → bump that segment; lower segments reset to `0`. Examples: `minor` on `1.0.5` → `1.1.0`; `major` on `1.4.2` → `2.0.0`.
- An explicit version string matching `\d+\.\d+\.\d+` → set the version to exactly that. Any leading `v` is stripped.

Reject anything else with a clear message; do not guess. `/deploy` passes its own version argument on when it runs these steps, and reads the version from the commit after.

---

**Preflights** (stop at the first that fails, and say which)

1. **The main checkout, on `main`.** The release commit is `HEAD` plus the bump, so uncommitted work stays out of the release: list what `/usr/bin/git status --porcelain` prints in the report, so nobody expects it to ship. Stop only if `conf/application.conf` is among it, since `/deploy`'s fast-forward would then fail.
2. **Nothing new on GitHub.** `/usr/bin/git fetch -q origin && /usr/bin/git fetch -q github`, then `/usr/bin/git merge-base --is-ancestor github/main HEAD`. If GitHub holds commits `main` lacks, the release must include them: run `/deploy`'s GitHub-merge preflight on its own first, then this command.
3. **Every commit is signed and committed by you.** Run `/deploy`'s signature preflight as written; a commit it lists fails the release at GitHub whatever the candidate says.
4. **The version.** Compute the new version from `application.version` and the argument. If the line is missing, stop: this command runs only against a project that uses that key.
5. **Jenkins' verdict on `main`'s HEAD** (JF-1620), so that a failing test or an open Sonar issue is fixed before the notes are written and a candidate spent. Run `node bin/main-build.mjs wait` from the main checkout as a background command: it prints the verdict on the build a landing started, waits for one still running, and starts one when HEAD has none, about 7 minutes. No build of `main` starts from here until the release is out, since a landing starts none while this check's worktree, its candidate or the release's builds are there.
   - **Exit 0:** green. Go on, with the build's number in the report.
   - **Exit 1:** red, with its failed tests or open Sonar issues named. Fix them on `main` first, or mark the issues with `/sonar`'s verdicts, then start this command again. A build red only on issues Sonar no longer shows open (`mcp__sonarqube__search_sonar_issues_in_projects`), because they were marked since, counts as green: the candidate checks them again. A commit it names for a credential stops the check, as step 9's scan would.
   - **Exit 2:** Jenkins gave no verdict. Say so in the report and go on: the candidate runs the same tests and the same analysis.

   Step 7 makes the release commit over the HEAD this verdict is on. If `main` has moved since, run this preflight again.

Then, never stopping: `node bin/jira-release.mjs audit` lists each JF ticket out of step with `main` since the last `v*` tag (JF-504), such as one still In Progress that a commit names or one in Review that none does. It changes nothing, and exit 1 only means it listed something; exit 2, Jira or git not asked, is reported the same way. Keep its lines for the report: moving a listed ticket is its owner's or the operator's call, and a ticket left out of Review is one the release's `done` step will leave behind.

**A second candidate for the same version** (JF-1584)

When this version's last candidate, candidate N, went red, on Jenkins or in its Mac run (JF-1597), and was then fixed on `main`, or had its Sonar issues marked, this check is its second candidate. Candidate N's notes, secret scan and Mac run already covered everything up to its base, so this one starts there. Ask, from the main checkout:

```bash
node bin/candidate-previous.mjs <NEW_VERSION>
```

It finds the version's candidate with the highest rc among the newest 30 `JClaw-candidate` builds, and the release commit that build checked out, which stays in this clone after step 14 deletes its branch. That commit's parent is the candidate's base, and its body is the notes (`bin/README.md` § candidate-previous.mjs).

**Exit 1 prints `full: <why>`: run every step as written.** That is the path for:
- a version's first candidate;
- a last candidate still building, or green with a kept Mac log that passed: `/deploy` ships a green one, and one `main` has moved past was overtaken by new work, not fixed;
- a release commit the clone lacks, or one not titled `Release v<NEW_VERSION>` over one parent;
- a base `main` no longer contains, as after a rewrite;
- a release tagged after the base.

Exit 2, Jenkins or git not asked, is the full path too, and step 10 stops if Jenkins is still out of reach.

**Exit 0 names the candidate, its `base` and `release`, and each fix commit after the base.** Only these steps change:
- **The notes (steps 5 and 6).** `notes reuse`: take candidate N's notes, `/usr/bin/git log -1 --format=%B <release>` less its `Co-Authored-By:` trailer, and end them with the trailer step 6 specifies. `notes rewrite`: write them as steps 5 and 6 do, starting from candidate N's and changing only what the commits it names change. A fix changes the notes when its subject names a ticket they do not name, when its scope is `deps`, or when it is a `feat`, `fix`, `perf` or `revert` that changes a file outside the tests and the tooling. A `sonar` fix, a `refactor`, `test`, `style`, `docs`, `chore`, `ci` or `build` commit leaves them as they are, since the notes say what changed for a reader. The script applies this rule and gives each commit's reason. Change what the operator has asked to change in them since. Rewrite them also when a GitHub Release was published after candidate N's release commit was made (`gh release view --repo tsukhani/jclaw --json tagName,publishedAt`), since the notes start from the newest Release.
- **The secret scan (step 9).** Run `/secret-scan since <base>` instead of `/secret-scan` with no argument. It covers the commits after the base up to this release commit, and their messages, the notes included. Step 10 pushes a candidate only once step 9 has passed, and only then does its build start, so candidate N's own scan was clean up to its release commit. `./jclaw.sh check` and the `bin/` tests run as step 9 says.
- **The Mac run (step 12).** `mac narrow`: run the classes `bin/select-tests.mjs` picks for the fix's diff (`--base <base> --head HEAD`), plus the Mac-only set step 12 names. `mac full: <why>`: step 12 as written. The run narrows only when candidate N's Mac run passed: its log, which step 12 keeps, shows a finished run with nothing failed, and the live-browser tests on unless no backend test was due. A run cut short or red left classes the fixes may not reach untested on the Mac.

Every other step runs as written: a new signed release commit over the new `HEAD`, the next rc, and the whole Jenkins candidate build. Report the path in step 15: the candidate this one followed, the notes kept or rewritten, the scan's range and the Mac run's scope.

**Write the release notes**

5. **The range the notes cover.** The commit body *is* the GitHub release notes: `Jenkinsfile`'s RELEASE stage copies it verbatim (minus the `Co-Authored-By:` trailer) into `gh release create`. So the audience is a reader on the Releases page, and the span they see is **from the last published Release**, not from the last tag. Those differ: `/deploy` tags every version whose build passes, while a Release is cut only when the operator asks for one, so several versions routinely sit between them.

    ```bash
    # Tag of the newest published Release — the reader's actual starting point.
    PREV=$(gh release view --repo tsukhani/jclaw --json tagName --jq .tagName 2>/dev/null)
    # Fall back to the previous tag if the repo has no Releases yet.
    [ -n "$PREV" ] || PREV=$(/usr/bin/git describe --tags --abbrev=0 HEAD 2>/dev/null)
    /usr/bin/git log "$PREV"..HEAD --no-merges --format='%h %s%n%b'
    ```

    Read that log properly. Subjects alone are not enough, because a subject can describe an approach a later commit reverses. Where two commits in the range supersede each other, chronicle **where it landed**, not the journey.

6. **Compose the message:**
    - Title line: `Release vNEW_VERSION` (e.g. `Release v0.7.6`).
    - **The body opens with this Docker block, word for word, above the first `### Section`, in every release's notes, a version-bump-only release included, until the operator says to drop it** (JF-890). A release made before JF-890's fix tells a Docker install to run `docker compose pull && docker compose up -d`, which re-pulls the image `install-docker.sh` pinned and upgrades nothing. The only newer text such an install reads is the newest Release's notes, which its Upgrade panel fetches live, so a release that leaves the block out removes it from every stuck panel the day it ships.

      ```markdown
      > **Docker installs:** to upgrade, run `install-docker.sh` again on the host, in the folder that holds `docker-compose.yml`: `curl -fsSL https://github.com/tsukhani/jclaw/releases/latest/download/install-docker.sh | sh`. If the Upgrade panel tells you to run `docker compose pull && docker compose up -d`, that only pulls the version you already run, because `install-docker.sh` pins the image.
      ```
    - Body: **reader-facing release notes covering the whole range from step 5**, in the shape the play1 fork uses (see `/opt/play1/.claude/commands/deploy.md` and any recent `gh release view --repo tsukhani/play1`):
      - `### Section` headings grouping the work by what a reader cares about — the feature area, `Fixes`, `Dependencies`. Not one heading per commit.
      - Under each, `- **Bold lead clause naming the change.**` followed by prose: what it does for the user, and the why or consequence where that isn't obvious. Name the ticket in parentheses when there is one.
      - Dependency bumps collapse to a single compact bullet list; don't give each its own paragraph.
      - A trailing `Note:` paragraph for anything genuinely surprising a reader would otherwise trip over.
      - Write for someone who has not read the diff and does not know the internals. No file paths, no function names, no "refactored X" — say what changed for them.
      - Leave out test results (the operator's rule, 2026-12-30): no figures from a test or a replay, and nothing on how, or whether, a change was tested. The notes tell the public what the release brings, and contributors what changed in the development workflow and its components.
    - If nothing shipped but the bump, write `Version bump only; no code changes since v<OLD_VERSION>.`
    - Keep it publishable: this lands on the **public** GitHub mirror, so no credentials, customer specifics, or unreleased commercial plans (AGENTS.md, Commit Messages Are Public).
    - Trailer: the `Co-Authored-By:` line your standing instructions specify, which names the model actually authoring the commit. **Do not hardcode a model version in this file.** It goes stale at every model bump, and a wrong trailer breaks nothing, so the drift would survive. If your instructions specify no trailer, omit it rather than guessing a model name.

    `/deploy` ships this commit unchanged, so the notes are written once, here. A failed check discards them with the commit, and the next check writes them again over its own range, unless it is a second candidate, which takes them from the release commit of the candidate it follows.

**Make the release commit**

7. **A detached worktree at `HEAD`**, so neither `main` nor the shared checkout moves: `/usr/bin/git worktree add --detach .claude/worktrees/release/v<NEW_VERSION> HEAD`, and record `BASE=$(/usr/bin/git rev-parse HEAD)`. Its `post-checkout` hook seeds `certs/.env` with a secret of its own. Run steps 8 to 9 and 12 inside it.
8. **Bump, refresh the notices, and commit.** In the worktree's `conf/application.conf`, replace the `application.version=` line with the Edit tool, so exactly one line changes. Then regenerate `THIRD-PARTY-NOTICES.md` for what this release ships, so each tag's copy matches its bundle (JF-502). The task reads the web bundle's packages, so install the frontend from its lockfile (the pnpm store already holds it) and build the SPA first, as the release zip is built:
    ```bash
    (cd frontend && pnpm install --frozen-lockfile)
    ./gradlew --quiet playFrontendSpa thirdPartyNotices
    ```
    `/usr/bin/git status --porcelain` must now list `conf/application.conf` and, only when the release ships components other than the committed copy lists, `THIRD-PARTY-NOTICES.md`. Anything else is a tracked file the build wrote: go to step 14. Then create the **signed** commit with a HEREDOC so line breaks survive the shell; `-a` takes the notices when they changed:
    ```bash
    /usr/bin/git commit -S -am "$(cat <<'EOF'
    Release v<NEW_VERSION>

    <the release notes from step 6>

    <Co-Authored-By trailer per step 6>
    EOF
    )"
    ```
    Record `REL=$(/usr/bin/git rev-parse HEAD)`. Check its shape before anything goes out: `/usr/bin/git diff --name-only <BASE> <REL>` prints `conf/application.conf`, with `THIRD-PARTY-NOTICES.md` above it when the notices changed, and nothing else, and `/usr/bin/git log -1 --format='%G? %ce' <REL>` prints `G` and your committer email.
9. **The gates Jenkins never runs, on this commit.** Lint, Stylelint, the typecheck and the `bin/` tests run nowhere on Jenkins (JF-445), and neither does a secret scan. In the worktree, with the frontend step 8 installed, run both, and on a failure go to step 14:
   ```bash
   ./jclaw.sh check
   (unset $(/usr/bin/git rev-parse --local-env-vars) && node --test bin/*.test.mjs)
   ```
   Once both have passed, run `node bin/release-checked.mjs record` in the worktree. It writes `<REL>` and its tree to `jclaw-release-checked.json` in `$(/usr/bin/git rev-parse --git-common-dir)`, the git directory every worktree of this clone shares, so that the pre-push hook of `/deploy`'s push of this very commit, within 24 hours, skips these two rather than running them again (JF-1587). It refuses, recording nothing, when the worktree holds a change or a file `<REL>` does not. A refusal fails nothing: the hook then runs the checks itself.
   Then, in the worktree, run `/secret-scan` with no argument, as written there: it scans every tracked file across every commit after the last `v*` tag up to this release commit, and those commits' messages, this one's release notes included, which is everything the release publishes. Any finding it reports fails the gate, whatever its severity, because a reported finding has already passed the scan's own verification and the release would publish it to GitHub. Go to step 14 then. A CLEAN verdict counts only with its control passed, as the scan's report states.

**Run the candidate**

10. **Name the candidate branch, then push the release commit to it** from the **main checkout**. `node bin/candidate-rc.mjs <NEW_VERSION>` prints `<N>`, one past the highest rc of that version among the `JClaw-candidate` builds' names and the `candidate/*` branches on `origin`, failed attempts included (JF-471). It exits 2 when Jenkins or `origin` cannot be asked: stop, as at a failure. Then push, with the full SHA and the name written out, because the policy guard reads the command before the shell expands a variable:
    ```bash
    /usr/bin/git push origin <REL>:refs/heads/candidate/v<NEW_VERSION>-rc.<N>
    ```
    The guard passes this form only: a `Release vX.Y.Z` commit whose one parent is on `main`, which changes `conf/application.conf`, carrying `<NEW_VERSION>` there, and at most `THIRD-PARTY-NOTICES.md` besides, pushed from the main checkout on `main` to `origin`, on a branch `origin` does not hold yet, created once and never moved. The pre-push hook skips the local tests, which the candidate build and step 12 run. This branch is what keeps the commit once the worktree is gone.
11. **Start the build** in the `JClaw-candidate` job: `mcp__jenkins__triggerBuild` with `jobFullName: "JClaw-candidate"` and `parameters: {"CANDIDATE": "<REL>", "CANDIDATE_BRANCH": "candidate/v<NEW_VERSION>-rc.<N>"}`, then follow the queue item (`mcp__jenkins__getQueueItem`) to its build number. That job checks out the candidate branch, so the build runs the release commit's own Jenkinsfile and its Bitbucket status lands on that commit (JF-453). It names itself after its branch, `v<NEW_VERSION>-rc.<N>`, and refuses a branch naming another version (JF-471). It is analysed as the version the commit carries: the rc is a label, never in the artifact (JF-465). If Jenkins has no such job, `node bin/candidate-job.mjs --apply` creates it from the `JClaw` job.
12. **Meanwhile, run on this Mac the tests the candidate cannot** (JF-447): the live-browser classes, which only `./jclaw.sh test` turns on, and the macOS sides of tests that branch on the OS, since Jenkins runs on Linux. When the range since `origin/main` changes a backend input (`bin/select-tests.mjs` for it prints anything but `NONE`), it is the classes `node bin/select-tests.mjs --mac` lists (JF-1585): those reading `JCLAW_PLAYWRIGHT_TEST`, those branching on the OS or on whether the disk ignores letter case, and those depending directly on an `app/` class that reads `os.name`, by the rules in `bin/README.md`, 96 of 1,188 classes on 2027-01-01, run in the worktree, so the Mac tests the release commit itself. The candidate runs every class on Linux, so the Mac no longer reruns the whole suite, about 5½ minutes on 6 JVMs: the set took 2 min 36 s in a fresh worktree with the live-browser classes on (2026-12-27, when it was 70 classes). A macOS-only failure in a class that names neither the OS nor letter case is then caught only by a Mac run that includes that class, such as the tests of the ticket that changes it or `/renovate`'s full suite, a risk the agent-setup audit of 2026-12-27 judged medium-low. Wait until `pgrep -fl 'gradle-wrapper[.]jar.* (test|playAutotest)( |$)' | grep -v -e --tests -e -Ptests=` and `pgrep -fl '[.]githooks/pre-push'` print nothing, then run it in the background, redirected to its kept log in the main checkout and never piped:
    ```bash
    ./gradlew --quiet compileTestJava
    sel=$(node bin/select-tests.mjs --base origin/main --head HEAD)
    [ "$sel" = NONE ] || sel=$(node bin/select-tests.mjs --mac) || sel=ALL   # a release no backend input changed runs nothing; exit 2 from --mac runs the whole suite
    case "$sel" in NONE) scope=none ;; ALL) scope=all ;; *) scope=$sel ;; esac
    main=$(dirname "$(/usr/bin/git rev-parse --path-format=absolute --git-common-dir)")
    JCLAW_TEST_BACKEND="$scope" JCLAW_TEST_FRONTEND=0 ./jclaw.sh test > "$main/logs/release-check-v<NEW_VERSION>-rc.<N>.log" 2>&1
    ```
    `/deploy` and a second candidate read that log, and one that is missing or cut short counts as not passed, so run the last line for `none` too: the log then says no test was due, which passes (JF-1597).
    Its first line says whether the Chromium build the Java Playwright pins is installed, and so whether the live-browser classes ran (JF-452). When it names that build as not installed, run `./gradlew playwrightInstall` and this step again before reporting the Mac run. The frontend run is the candidate's.
13. Wait for the candidate. Of the 20 candidates from v1.1.1-rc.1 to v1.1.6-rc.2, each green one took 13–19 minutes (Build, Test, Sonar, Package, the upgrade rehearsals and the image), and each red one stopped after 5–10, most of them at Sonar, so a first wait sized for a green run leaves a red one sitting idle. Start a background `sleep 300`, check when it fires with `mcp__jenkins__getBuild` (`jobFullName: "JClaw-candidate"`, `tree: "number,building,result,displayName,description"`), and then every two minutes until `building` is false.

**Report**

14. **When either fails:** say which, and what failed. For the local gates of step 9, the failing command's output, or the secret scan's report, whose remediation leads with rotation. For the local run, its summary names each failed check's `logs/test-*.log`. For the candidate, the failing stage; for tests, `mcp__jenkins__getTestResults`; for Sonar, the build log lists each open issue under the stage (`mcp__jenkins__searchBuildLog` for `open Sonar issue`). Then drop the release commit: delete its candidate branch if step 11 started its build (`/usr/bin/git push origin --delete candidate/v<NEW_VERSION>-rc.<N>`), and leave a branch whose build never started, so the next check takes the number after it; `/deploy` deletes that branch with the release; if the candidate itself went green, un-keep its build so its files fall back under the job's retention (`node bin/candidate-keep.mjs --drop <REL>`); and, once step 12's run has ended if it started, remove the worktree from the main checkout (`/usr/bin/git worktree remove .claude/worktrees/release/v<NEW_VERSION>`, never `--force`; if it refuses, report what is left in it). `main` and both remotes are as they were, so fix the failure, or accept or mark the Sonar issues with `/sonar`'s verdicts, and run this command again with the same argument: it makes a new release commit for the same version, as a second candidate when this one's build ran. Run by `/deploy`, a failure ends that run too, with nothing pushed to `main`, except a candidate red only on open Sonar issues: `/deploy` then runs `/sonar` on them, applies its verdicts and runs this check again (its candidate preflight).
15. **When both pass**, the candidate ending `SUCCESS` (its description reads `tested <REL>`) and `node bin/candidate-previous.mjs mac v<NEW_VERSION>-rc.<N>`, run from the main checkout once the local run has ended, exiting 0 (it reads the kept log as `/deploy` will, and exit 1 names what step 12 still owes or what failed): list the tests the Mac run skipped on an assumption, with each reason, from the worktree (`grep -o 'message="org.opentest4j.TestAbortedException: Assumption failed: [^"]*' build/test-results/test/TEST-*.xml`, one line per test; a test disabled for the OS records a bare `<skipped/>` and is not listed), such as the macOS tmux probes in `SandboxSameUserServiceTest` where tmux is not on the `PATH`, so a green run is not read as covering them. Then remove the worktree as in step 14, keeping the candidate branch. Say the candidate is green for v<NEW_VERSION> as its rc label and `<REL's first 12>`, which classes ran on the Mac and which tests it skipped, the secret scan's range and verdict, each `SBOM lacks`, `CBOM lacks` and `CBOM not made` line of the candidate's log (`mcp__jenkins__searchBuildLog`), a jar or cryptography call the release's lists leave out, which stops nothing (JF-1199, JF-1623), any uncommitted work preflight 1 listed, and the tickets the Jira audit listed. Run by `/deploy`, that goes into its report, and `/deploy` goes straight on to ship `<REL>`: offer nothing. Run alone, offer the operator both next steps: `/deploy`, which fast-forwards `main` to this commit, pushes it and tags it, or `/deploy release`, which also publishes it as a GitHub Release. The choice is theirs (AGENTS.md Policy). Either holds only while `main` stays at `<BASE>`: a commit landing on it first needs a new check, which makes a new release commit for the same version.

---

**Notes**

- Candidates build in `JClaw-candidate`, never in `JClaw`: the Bitbucket plugin posts a build's status on the commit its SCM checked out, and `JClaw`'s webhook starts a build only when polling against its last successful build's checkouts finds a change, so those must stay `main`'s (JF-453). `JClaw`'s Jenkinsfile refuses a candidate. `bin/README.md` § candidate-job.mjs has the job's shape.
- A candidate whose Sonar analysis does not finish fails, where a push build would only turn UNSTABLE: an unverified candidate must not let the release skip Sonar.
- The candidate's image waits in a registry on the Jenkins host, bound to `127.0.0.1`, so nothing off that host can pull an unreleased image, and it costs no GHCR storage. The Cleanup stage of a GitHub Release deletes the images of candidate builds no longer kept.
- `/deploy` deletes the candidate branches its release supersedes, after both of its pushes succeed.
- Never push anything else from this command, never to `github`, and never move a candidate branch once it exists.
