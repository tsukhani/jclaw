# AFK factory

An unattended software factory for JClaw, built on [Sandcastle](https://github.com/mattpocock/sandcastle). It picks up
Jira stories in the active sprint that are labelled `afk` or belong to an epic labelled `afk`, and GitHub issues you
label `afk` when you set it up, has a coding
agent implement each one in its own isolated container,
runs the affected tests itself, has a second agent review the work, and hands you a local branch `agent/<KEY>` with a
brief on the ticket. It never pushes a story's branch or `main`, and merges only a story you labelled `afk-merge`. You review the branch, merge
it into `main` and ship it with `/deploy`.

## Architecture

```
                         Jira (JF, active sprint)
                              ▲    intake, claims, comments, transitions
┌─────────────────────────────┼──────────────────────────── your Mac ─┐
│  Harness  (LaunchAgent → run.sh → main.ts)                          │
│    plans rounds · drives Sandcastle · runs the gate · publishes     │
│                                                                     │
│    ~/.jclaw-factory/jclaw ── agent/<KEY> ──►  your checkout         │
│    (clone it works in)        (copied when done; you merge)         │
│             │ docker                                                │
│  ┌──────────┼─────────────────────────────── Docker Desktop VM ──┐  │
│  │          ▼                                                    │  │
│  │   sandbox        sandbox        planner    (devcontainer      │  │
│  │   story A        story B                    image, one each)  │  │
│  │      └──────────────┴──────────────┘                          │  │
│  │                     │  jclaw-factory: internal, no route out  │  │
│  │                     ▼                                         │  │
│  │               gateway (distroless)                            │  │
│  │                     │  jclaw-factory-egress: gateway only     │  │
│  └─────────────────────┼─────────────────────────────────────────┘  │
└────────────────────────┼────────────────────────────────────────────┘
                         ▼
     api.anthropic.com (POST /v1/messages, credential injected)
     allowlisted package hosts (Gradle, Maven, npm, PyPI, GitHub), HTTPS only
```

Three components, each with one job and one trust level. The harness on your Mac holds the Jira access and writes to
your checkout. The sandboxes run the agents and the code they write, and hold nothing. The gateway holds the model
credential and is the sandboxes' only way out.

### Harness

TypeScript that runs on your Mac: `main.ts` for the loop, `factory.ts` for the Docker side, `jira-tracker.ts` (set up
for JF by `jira.ts`) and `github.ts` behind `tracker.ts`, and `plan.ts`. The
LaunchAgent `com.jclaw.factory` keeps it running through `run.sh`, which reinstalls its dependencies whenever the
lockfile changes. Every two minutes it:

1. Polls Jira for To Do stories that carry `afk` or sit in an epic that does (see [A whole epic](#a-whole-epic)),
   keeping those whose blockers are Done or in Review with their work on `main`, and GitHub for open issues you labelled `afk` (see
   [GitHub issues](#github-issues)).
2. Rebuilds the sandbox image if `main` has moved, and has a planner agent predict each story's files, decide whether
   it needs BMAD, and decline one that should not be built at all. A story waits while its files overlap a branch awaiting review or a story already running.
   A running story holds its predicted files (all files, if the prediction is unknown) until its implement, build or
   rework phase completes, and from then on the files its branch changes against `main`, recomputed each round. A
   later review fix or repair can touch a file outside that diff after another story has started on it; nothing
   prevents that, but landing refuses a branch that conflicts with `main` and reports it.
3. Claims a story by assigning it to its own Jira user, moves it to In Progress, and runs it in a fresh sandbox:
   - **Implement**, or **rework** if you sent it back. A story that needs BMAD is **specced**, then **built**, by
     BMAD instead (see [BMAD stories](#bmad-stories)).
   - **Gate:** first `./jclaw.sh check --backend-only`, whose wildcard-import and import-order checks nothing else in
     the gate runs. A failure goes to a repair round without starting the tests, unless it also fails on `main`. Then
     the backend test classes the branch reaches, as `bin/select-tests.mjs` picks them against `main` one hop above a
     changed class, where the pre-push hook follows two (a branch made before 2026-12-30 follows two as well);
     Jenkins runs the full suite once the work is pushed. Each class with a failure is re-run alone, then on
     `main`, and judged test by test: a test that passes alone, or that fails on `main` too, is not counted, but the
     brief counts it. A test beside it that fails only on the branch is counted, and so is every failure in a class
     `main` does not have. A run that JUnit itself breaks off, such as one out of memory, blocks the story, since the
     classes after it never ran. There are up to two repair rounds and a 30-minute deadline. A branch that changes
     `frontend/`, the user guide in `docs/user-guide/` that the web app bundles, or `bin/llms-full.mjs` or the
     `chrome-extension/` scripts that frontend tests import, also gets the frontend checks
     `./jclaw.sh test` runs before a push, which the backend suite does not:
     `pnpm test`, `pnpm stylelint`, `pnpm lint` and `pnpm typecheck`. They are judged the same way: a failing test file
     is re-run alone, and a file or check that also fails on `main` is not counted.
   - **Review** by a second agent, then a **brief**. The reviewer fixes each defect the branch introduced at every
     place the branch repeats it. One in lines the branch did not change stays as it is: the brief lists it under
     "Pre-existing, left unchanged", and it does not block auto-merge. The harness files each as a JF story labelled
     `factory-found`, under the story's epic and linked to it, once per location ever: a location already filed,
     Done included, is not filed again. Findings from a GitHub issue are filed in Jira too, since an issue on the
     public mirror would publish a defect nobody has read yet. A filed story is in no sprint, so the factory builds
     it only once you plan it into one.
4. Copies `agent/<KEY>` into your checkout, moves the ticket to Review labelled `afk-review` and posts the brief.
   Review also holds stories already merged and waiting for a release, so your review queue is the stories in
   Review labelled `afk-review`; once one lands on `main`, by you or the factory, the label becomes `afk-merged`.
5. Merges a story in review that you labelled `afk-merge` (see [Auto-merge](#auto-merge)).

**Why it is necessary.** Everything that needs trust or judgement stays out of the model's hands. The agent never sees
a Jira token and cannot push or touch your checkout: it produces commits, and the harness decides what becomes of
them. The harness runs the gate itself because a ten-minute suite outlasts an agent's idle timeout, and because an
agent should not grade its own work. Deterministic code, not a model, handles ordering, claiming, recovery and
bookkeeping: blocked and overlapping stories wait, and an interrupted story is sent back to To Do and resumed from its
branch on the next start.

### Sandboxes (the devcontainer image)

One Docker container per story, and one for the planner, created by Sandcastle from `jclaw-devcontainer:local`. That
image is built from `.devcontainer/Dockerfile`, the same one the dev container uses: JDK 25, Node 26, pnpm,
uv, Claude Code and the Play fork. The story's worktree is mounted at `/home/agent/workspace`, and Claude Code runs
there as the unprivileged user `agent`.

**Why it is necessary.** The agent runs code it wrote itself or downloaded, steered by ticket text anyone with Jira
access can edit. A container keeps that code off your Mac. A fresh container per story means parallel stories cannot
collide on ports, the test database or files. Sharing the dev container's image means a green gate here is green in
your dev container. It also means one toolchain to maintain, where a separate factory image would drift.

**How it is locked down:**
- **The clone's `.git` is read-only**, apart from what a commit writes: objects, the `agent/` branches and the
  sandbox's own worktree directory. Git on the Mac honours `.git`'s hooks, config and attributes whenever Sandcastle
  or the harness runs it in the clone, so a sandbox that could write them could run code outside Docker. As a second
  guard, `host-git.ts` switches off hooks and fsmonitor for every git on the Mac, and keeps `git status` out of a
  repository nested in a story's folder, whose settings the sandbox wrote. So a change inside a submodule that is in no
  commit does not keep the folder.
- **Limits:** no root, no sudo, no setuid binaries, no Docker socket, 6 GB of memory and 8192 processes.
- **One test JVM:** Gradle runs the tests in one JVM here, for the agents and the gate alike, not the build's default of
  six, which need more than the 6 GB. That JVM has a 2.5 GB heap. The whole suite takes it about 20 minutes, so it still
  fits the gate's 30-minute deadline.
- **Network:** the `jclaw-factory` network is internal. It has no DNS and no route out, and the Mac's
  `host.docker.internal` is unreachable. The only way out is the gateway.

### Gateway

A small Node server (`gateway/gateway.mjs`) in a distroless container: no shell, no package manager, non-root,
read-only, no Linux capabilities. It has two ports:
- **`:8080`, the model route.** It forwards `POST /v1/messages` and `count_tokens` to Anthropic, attaching the real
  credential. Sandboxes carry only a placeholder. Every other Anthropic endpoint is refused.
- **`:3128`, the egress proxy.** It tunnels HTTPS to the hosts in `gateway/egress-allowlist.txt` and refuses
  everything else, `api.anthropic.com` included, so the model route is the only way to reach the model.

It reads the credential from `~/.jclaw-factory/.env`, mounted read-only, rather than from its environment. Docker keeps
a container's environment in its config, where `docker inspect` would show it. It reaches the internet through its own
network, `jclaw-factory-egress`, which no other container joins. On Docker's default bridge, any container on the
machine could have used its model route and billed your credential. It restarts on its own after a crash or a Docker
restart. If you stop it, the harness leaves it stopped: stopping it pauses the factory.

**Why it is necessary.** A sandbox needs exactly two things from the internet: the model and package downloads.
Without the gateway, one of two things goes wrong:
- The credential sits inside the sandbox, where a prompt-injected agent could read it and send it anywhere.
- The sandbox gets open internet access, and any file it can read can be sent out.

The gateway holds the credential and allows only those two paths. Everything that leaves goes through it, and it logs
every decision (`docker logs jclaw-factory-gateway`).

### Where things live

| Where | What |
|---|---|
| `.sandcastle/` (this directory) | Harness code, prompts, BMAD overrides, gateway code and allowlist, checks, installer |
| `~/.jclaw-factory/` (`FACTORY_HOME`) | Everything the harness writes: the clone it works in (`jclaw/`), `logs/`, `state/`, the Gradle and BMAD seeds, `lessons.md` |
| `~/.jclaw-factory/.env` | The model credential. It is mounted into the gateway only. |
| `~/.jclaw-factory/jira.env` | Jira access. Only the harness on your Mac reads it. |
| `~/.jclaw-factory/github.env` | GitHub access, optional. Only the harness on your Mac reads it. |
| `~/.jclaw-factory/settings.env` | Your [settings](#settings), optional. Only the harness on your Mac reads it. |
| `~/.jclaw-factory/board.json` | The factory's [board](#board): every story it holds and its state, for readers outside the harness |

Nothing the harness writes lives in the checkout, because `/deploy` stages the whole working tree. It only adds
`agent/<KEY>` branches there and, for an `afk-merge` story, fast-forwards `main`.

## A story's path

```
To Do (afk) ─► claimed, In Progress + afk-running ─► implement / rework ─► gate ─► review ─► brief
     ▲                                                                                   │
     │ you send it back with a comment                          agent/<KEY> copied to your checkout
     │                                                                                   ▼
     └──────────────────────────────── Review ◄───────────────────── brief posted on the ticket
                                          │
     you merge it, or label it afk-merge and the factory does; it stays in Review until a release
```

- **When it fails:** a story the factory gives up on gets the `afk-blocked` label and a comment saying why. Remove the
  label and the next poll moves the story back to To Do and retries it. A model API overload is the exception (see [Operating](#operating)).
- **When the harness stops:** an interrupted story still has `afk-running`. The next start sends it back to To Do,
  and its branch keeps what it had committed. If a run left uncommitted changes in its worktree, the story is blocked
  before anything else runs, and the comment names the files and the worktree: commit or discard them there first.

### A whole epic

Label an epic `afk` and every To Do story in it that is in the active sprint becomes a candidate, with no label of its
own. The epic itself need not be in the sprint.

The order comes from the stories, not the epic. A story starts only once every story that blocks it is Done, or is in
Review with its work on `main`, so link the stories with Blocks to set the order. Done waits for the release that
ships a story (JF-504), so the factory reads `main` itself: a blocker has landed once the factory's merge commit for
it is there, once `main` holds its `agent/<KEY>` branch, or, with no such branch left, once a commit subject on `main`
names its key. A blocker still In Progress holds whatever has landed, since a story built over several commits is
named by its first: move it to Review once all its work is on `main`. Stories with no link between them may run at the same
time, in board rank order, as far as `FACTORY_MAX_PARALLEL` and the file-overlap plan allow. A chain therefore costs one
review and merge per link. Blocks links between epics are not read.

- **To leave one story out,** label it `no-afk`.
- **To stop,** remove `afk` from the epic. Stories not yet started are no longer taken. The harness adds `afk` to a
  story when it starts it, so one already running, in review or sent back stays with the factory.
- A story added to the epic later is picked up at the next poll.

### Auto-merge

Label a story `afk-merge`, or its epic, and once it is in Review the factory merges it the way you would. It rebases
`agent/<KEY>` onto your checkout's `main` with every commit re-signed and committed as you, the only committer GitHub
verifies your key for; the agent stays the author. It merges it with a signed merge commit, leaves the story in
Review labelled `afk-merged` in place of `afk-review`, which keeps it out of the merge queue, for `/deploy` to move
to Done when a release carries it, and deletes the branch in your checkout and in its
clone. It never pushes `main`, so `/deploy` still ships
it. The label works before the story is built or after, and `no-afk-merge` exempts one story of a labelled epic.

- **When `main` moved** since the branch was built, the gate runs again on the rebased branch in a sandbox first.
  When it has not moved, the review's gate already covers that exact tree.
- **Your checkout is never disturbed.** The rebase and the merge happen in a throwaway worktree of the clone, and your
  `main` only fast-forwards. If you have a local change on a file the merge touches, a merge or rebase in progress,
  or `main` moved meanwhile, the factory waits and tries again at the next poll.
- **Jenkins tests `main` after the merge**, with the whole suite and Sonar, neither of which a story's gate runs: the
  factory asks for the build with the command `./jclaw.sh land` ends with, `node bin/main-build.mjs landed`, which puts
  the commit on a `main-build/<sha>` branch on `origin`. Jenkins runs one such build at a time, so while one runs, or a
  release is under way, the request waits in `state/main-build-due` and the factory asks again at each poll. Stories
  merged close together share the next build of the newest `main`, so the last of them is never left untested.
  What Jenkins found is in `logs/factory.log` at the next merge, and the next landing or `/release-check` prints it.
- **What it refuses:** a brief that did not validate or has an unmet criterion, a branch
  that changed since it was offered, a conflict with `main`, a red re-gate, any change to a file under
  "(!) Runs on your Mac once merged", which a human must read, and any change to a file under "(!) Trust boundary",
  which a human must review: the code that decides who may do what or guards secrets, the sandbox, outbound
  destinations or release signing, and the allowlists that pin it (`TRUST_BOUNDARY` in `plan.ts`). The label says
  the operator trusts the story; what the change touches decides whether it lands unread. A refusal comments on the ticket, leaves the story in
  Review, and takes `afk-merge` off the story (or adds `no-afk-merge` when the label came from the epic), so nothing
  retries until you put it back.

Signing uses your own git configuration, so the key must sign without a prompt. An SSH key with no passphrase, or one
held by an agent the LaunchAgent can reach, works.

### Declined stories

The planner also judges each new story before anything is built. It declines one that asks for no coherent change,
is about something other than this repository, or asks for something harmful, such as removing a security control or
exposing a credential. It never declines a story for being vague, large or hard; when unsure, it builds. A declined
story gets a comment with the reason and the `wont-do` label, which takes it out of intake. The factory never closes
it. Close it if you agree. If not, remove `wont-do`, and the factory builds it as written without judging it again. A
story that was already built or offered for review, or one pinned with `FACTORY_TICKET`, is never declined.

### BMAD stories

The planner decides which stories BMAD builds, as it predicts their files. BMAD takes about twice the agent time, so the
planner chooses it for a ticket that leaves work to judgement: vague or open acceptance criteria, a spike or research,
a design decision the rest depends on, or a new component or a change across layers. A precise, mechanical ticket or a
small bug with a clear fix is built plain. Labels override it: `bmad` forces BMAD and `no-bmad` forbids it, and
`no-bmad` wins when a ticket has both, because the harness adds `bmad` itself when BMAD starts. That way a ticket's
labels always show how it was built. The plan log line and the review comment give the planner's reason, and each
story's `report.json` records it. A story resumed from commits on its branch keeps the way it was first built.

BMAD's unattended `bmad-build-auto` then does the implementing, in two runs in the same sandbox:

1. **Spec:** it reads the ticket and the code and writes a ready-for-development story spec: tasks with file paths,
   Given/When/Then acceptance criteria and a code map. It halts there. If it can read the ticket more than one way, the
   story is blocked with its questions in the comment, before any code is written. Answer them on the ticket, then
   remove `afk-blocked`.
2. **Build:** it implements the spec in a subagent, runs the spec's verification, reviews the diff with four reviewer
   subagents, fixes what they find and commits.

The harness then gates, reviews and briefs the branch as it does any other. BMAD's spec, with its review's triage and
deferred findings, is saved as `~/.jclaw-factory/logs/<KEY>-spec.md`, and the review comment names it. A rejected
`bmad` story is reworked with the ordinary rework prompt.

BMAD is gitignored, so the sandboxes get the install `./jclaw.sh setup` made in your checkout. The harness copies it,
with `.sandcastle/bmad/bmad-build-auto.toml`, into `~/.jclaw-factory/bmad-seed`, which every sandbox mounts read-only.
That file adds the factory's rules for BMAD's runs and its implementation subagent: stay on the branch, never run the
full suite, no push, no Jira. Without an install in the checkout, a `bmad` story is blocked, and other stories are
unaffected.

### GitHub issues

Add `~/.jclaw-factory/github.env` holding `GITHUB_TOKEN=…`, and the factory also takes open issues of the checkout's
GitHub repository (its `github` remote, or `GITHUB_REPO=owner/name` in the same file) that you labelled `afk`. Make the
token fine-grained, limited to that one repository, with Issues read and write and nothing else. Without the file,
GitHub is off and the factory reads Jira alone. The startup line says `watching the active sprint and GitHub issues`
when it is on.

Issue #12 becomes story `GH-12` on branch `agent/GH-12`, with the same planning, BMAD decision, gates, review and brief
as a Jira story. GitHub has no statuses, so the factory's states are labels it manages itself: `afk-running` while it
works, `afk-review` once it has posted the brief, `afk-blocked` when it gives up. To send an issue back, comment on it
and remove `afk-review`. The review comment's merge command adds `Closes #12` to the merge commit, so `/deploy` closes
the issue when it pushes to GitHub. An issue the factory merged through `afk-merge` moves from `afk-review` to
`afk-merged` until then, and only an `afk-merge` label you applied counts. GitHub issues have no dependencies here: each runs as soon as its files are free.

The repository is public, so anyone can open an issue or comment on one, but only you can label it. The agent therefore
reads an issue as it stood when you applied `afk`, plus your own later comments. A comment someone else wrote or
edited after your label is left out. If someone else edits the issue's title or body after your label, the factory
blocks the story and says why: remove `afk` and add it again to approve the issue as it now reads, then remove
`afk-blocked`. An `afk` label applied by anyone but you is ignored.

## Security model

**What an agent can reach:**
- the model, through the gateway
- allowlisted package hosts
- its own worktree
- commits on its own `agent/` branch

**What it cannot reach:**
- any credential
- the internet beyond that allowlist
- your Mac, or the clone's hooks and config
- `main`
- Jira, GitHub, and your checkout

**Risks that remain, and how they are handled:**
- **Merging runs its code.** Once you merge a branch, its code runs on your Mac through hooks, build scripts and the
  suite `/deploy` runs. The review comment lists every changed file of that kind under
  "(!) Runs on your Mac once merged", and you should read those line by line. Auto-merge never merges such a branch.
- **A change can widen what an agent may do** without running anything on your Mac. The review comment lists every
  changed trust-boundary file under "(!) Trust boundary", and auto-merge never merges such a branch either.
- **A sandbox can move another story's `agent/` branch** in the clone, because commits need that ref directory
  writable. `main` stays out of reach, and a tampered branch shows up in its review.
- **Sandboxes can reach each other** on the factory network. Cutting that would cut them off from the gateway too.
- **uv and Claude Code** install their latest release whenever the image rebuilds, so a bad upstream release would
  arrive without review.
- **An agent can spend your model quota** through the model route. That comes with letting it think.

## Following main

The factory takes its versions from main:
- **The sandbox image** is rebuilt from main's `.devcontainer/Dockerfile` before a round plans or starts stories,
  whenever main has moved.
  - The Dockerfile reads the Play fork from `.play-version` and pnpm from `frontend/package.json`.
  - It pins the base image by digest, for Renovate to move.
  - It installs the latest uv and Claude Code whenever one of those inputs changes.
  - If a build fails, stories wait until main is fixed (`~/.jclaw-factory/logs/image-build.log`).
- **The gateway** is replaced when its image pin, code or allowlist changes on main. Renovate moves its image digest.
- **The harness itself** exits, while idle, when `.sandcastle/` changes on main, and launchd starts it again on the new
  code. Sandcastle bumps are reviewed rather than automerged: it ships breaking changes as patches before 1.0, and the
  `.git` lockdown wraps its Docker provider.

BMAD is the exception: it follows your checkout, not main. The BMAD seed is replaced, while idle, when
`./jclaw.sh setup` changes the install or `.sandcastle/bmad/bmad-build-auto.toml` changes.

## Setup on a Mac

Prerequisites: Docker Desktop running, Node 24 or newer, pnpm 12 or newer, a JClaw checkout, and a Jira personal access token.

1. Create `~/.jclaw-factory/.env` holding the model credential: `CLAUDE_CODE_OAUTH_TOKEN=…` (from `claude setup-token`) or
   `ANTHROPIC_API_KEY=…`.
2. Create `~/.jclaw-factory/jira.env` holding `JIRA_URL=…` and `JIRA_PERSONAL_TOKEN=…`. The token stays out of `.env`
   because the gateway mounts that file, so no container ever holds it.
3. Run `.sandcastle/install-agent.sh`. It checks the prerequisites, builds the sandbox image if it is missing (several
   minutes, once), installs dependencies, and loads the LaunchAgent `com.jclaw.factory`.

On first start the harness clones your checkout into `~/.jclaw-factory/jclaw`, creates the gateway, and seeds the
sandboxes' Gradle cache from `~/.gradle`. Without that cache, each sandbox downloads its dependencies through the
gateway. The clone's `main` then follows yours, through an amend or rebase as well, since the factory
never commits to it. Re-run the installer after moving the checkout or changing your Node install, because the agent records both
paths.

## Several developers

Each developer's harness takes unassigned `afk` stories and its own. It claims a story by assigning it to its own Jira
user, because every JF transition is global, so moving a story locks nothing. The claim is best effort: the harness
re-reads the assignment two seconds later before it moves the story to In Progress.

A story's branch lives only on the machine that built it. So a rejected story stays assigned to that developer, and
only their harness reworks it. Any other harness that picks it up blocks it with a note saying so. Run one harness per
Jira user.

## Operating

- **Watch:** `tail -f ~/.jclaw-factory/logs/factory.log`. Each story's phases are logged under `~/.jclaw-factory/logs/<KEY>-*`.
  For a program, read `~/.jclaw-factory/board.json` (see [Board](#board)) rather than the log, whose wording changes.
- **Pause:** `docker stop jclaw-factory-gateway`. No new stories start, and stories already running fail. Resume with
  `docker start jclaw-factory-gateway`.
- **Stop the harness:** `.sandcastle/install-agent.sh --remove`.
- **Review:** a story labelled `afk` alone waits as the branch `agent/<KEY>` until you land it, and nothing of it reaches
  `main` or Jenkins before that. Read any file listed under "(!) Runs on your Mac once merged" line by line,
  and review any listed under "(!) Trust boundary" against [trust](../docs/agents/trust.md).
  Then land it with the commands its ticket comment gives, run in your checkout:

  ```bash
  git worktree add .claude/worktrees/agent/<KEY> agent/<KEY>
  git -C .claude/worktrees/agent/<KEY> rebase --force-rebase --gpg-sign main
  ./jclaw.sh land agent/<KEY>
  ```

  The rebase signs the agent's commits, since the sandbox holds no key and GitHub's `main` refuses unsigned ones. `land`
  checks the branch, moves `main` to it and starts Jenkins' build of `main`, with Sonar. A GitHub issue's comment adds an
  empty commit before it, which closes the issue once it is on GitHub's `main`. Leave the story in Review: its work on
  `main` is what lets the stories it blocks start, the factory's next poll swaps its `afk-review` for `afk-merged`, and
  `/deploy` moves it to Done when a release carries it. Then remove the worktree and delete the branch in both places,
  since the factory's clone keeps its own copy: `git worktree remove .claude/worktrees/agent/<KEY>`,
  `git branch -d agent/<KEY>` and `git -C ~/.jclaw-factory/jclaw branch -D agent/<KEY>` (the re-sign gave the landed
  commits new hashes, so the clone's copy needs `-D`). Or label it `afk-merge` and the factory does all of this (see
  [Auto-merge](#auto-merge)).
- **Model API overloads:** when an agent phase (`spec`, `build`, `implement`, `rework`, `repair-N`, `review`, `brief`)
  fails and the last lines of that run in its log, `logs/<KEY>-<phase>.log`, carry Claude Code's
  `API Error` for a 529 overload, a 500, 502, 503 or 504, an `overloaded_error` or a rate limit, the story is not
  blocked. It goes back to To Do without `afk-blocked`, its branch keeps every commit, and a comment says the model API
  was overloaded and when the factory tries again. No round starts it before then: 10 minutes after the first
  consecutive overload, 20 after the second. The third consecutive overload blocks it as any failure does, with a
  reason naming the overloads. Any agent phase that completes resets the count (a gate does not), which lives in `state/overloads.json` so a
  restart keeps it; the board shows the story `waiting` until it is eligible again. Every other failure blocks.
- **Reject:** move the story back to To Do with a comment saying what to change. The next round reworks it on the same
  branch. The general rule behind your comment goes into `~/.jclaw-factory/lessons.md`, which every prompt includes.
  Promote a lesson into `AGENTS.md`, or delete it there.

## Board

The harness keeps `~/.jclaw-factory/board.json` current for readers outside it, such as JClaw's Software Factory
panel. It writes the file at start, after every poll, and whenever a story changes state or phase. Each write goes to a
temporary file in the same directory and is renamed over the old one, so a reader sees one whole document or the
other, never a partial one. `FACTORY_PLAN_ONLY` writes nothing.

```json
{
  "schema": 1,
  "updatedAt": "2026-10-05T09:12:44.120Z",
  "harness": { "pid": 4242, "startedAt": "2026-10-05T08:00:01.002Z", "main": "9c50828a…" },
  "settings": { "FACTORY_MAX_PARALLEL": 2, "FACTORY_CPUS": 6, "FACTORY_POLL_SECONDS": 120, "FACTORY_MODEL": "claude-opus-5-5" },
  "stories": [
    { "key": "JCLAW-1390", "summary": "Factory writes a board.json status file", "source": "jira", "autoMerge": false,
      "state": "running", "phase": "gate-1", "phaseStartedAt": "2026-10-05T09:10:02.311Z", "since": "2026-10-05T08:31:40.007Z",
      "logs": ["JCLAW-1390-gate-1-diag.json", "JCLAW-1390-implement.log"] },
    { "key": "JCLAW-1346", "summary": "Populate the graph at capture", "source": "jira", "autoMerge": false,
      "state": "waiting", "reason": "blocked by JCLAW-1380 (To Do)", "blockedBy": ["JCLAW-1380"],
      "since": "2026-10-05T08:31:40.007Z", "logs": [] }
  ],
  "blockers": [
    { "key": "JCLAW-1380", "summary": "Certify the extractors", "status": "To Do", "reason": "labelled no-afk",
      "blockedBy": ["JCLAW-1377"] },
    { "key": "JCLAW-1377", "summary": "Measure the live write rates", "status": "In Progress", "reason": "labelled no-afk",
      "blockedBy": [] }
  ]
}
```

- `schema` is an integer, 1 for this shape. A change a reader must handle differently raises it.
- `updatedAt` is when the file was written. `harness.main` is the clone's `main` the factory last built from (null
  before it knows). `settings` holds the values in effect, defaults included.
- `stories` is ordered by most recent change, first. `source` is `jira` or `github`. `autoMerge` is true when the
  story or its epic carries `afk-merge` and `no-afk-merge` does not exempt it. `since` is when the story entered its
  state. `logs` names the files under `~/.jclaw-factory/logs/` that belong to the story.
- `blockers` lists the open stories the factory will not build that keep a candidate waiting, directly or through
  another such story, in the order the poll found them. `reason` says why each is no candidate: `labelled no-afk`,
  `labelled wont-do`, `labelled afk-blocked`, `not labelled afk`, its status when that is not To Do (such as
  `In Progress`), or `outside intake` for anything else, such as another sprint or another assignee. `blockedBy` holds
  its own open blockers' keys, as a waiting story's does. Each poll rewrites the list once it has started its stories,
  a `FACTORY_TICKET` round included. It reads at most 50 stories, and the epic of each whose own labels neither hold it
  nor carry `afk`, so up to 100 requests. A read that fails, or a poll that could not read a source's candidates, keeps
  the last list, and a restart keeps it until its first walk. A story the board holds in `stories` is never listed here
  too, and a GitHub issue has no blockers. A reader takes a missing `blockers` or `blockedBy` as empty, so a board from an older factory still
  reads.

| `state` | Extra fields | Means |
|---|---|---|
| `waiting` | `reason`, and `blockedBy` while open stories block it | A candidate not started: blocked by named stories, a named file overlap, every slot busy, interrupted by the last stop, or a model API overload with the time it is eligible again. `blockedBy` holds the keys of the open stories blocking it |
| `running` | `phase`, `phaseStartedAt` | `picked-up`, then `implement`, `rework`, `spec`, `build`, `gate-N`, `repair-N`, `review`, `gate-review`, `brief`, each gate after its `-check` phase; a landing runs `merge`, then `gate-merge` |
| `review` | | Offered for review, awaiting a human |
| `blocked` | `reason` | The factory gave up, or would not start it (a won't-do verdict, or a GitHub issue edited after its label) |
| `refused` | `reason` | Auto-merge refused it; it stays in review |
| `merged` | `sha`, `by` | `by` is `factory` for an auto-merge, or `operator` when a story in review landed on `main` by hand or turned Done. `sha` is the merge commit, or null when no `Merge branch 'agent/<KEY>'` commit is on `main` |

A story leaves the list 14 days after it reached `merged` or `blocked`, and a waiting story leaves as soon as it is no
longer a candidate. The file holds only the fields above: never ticket text, comments or a credential.

## Settings

The first four go in `~/.jclaw-factory/settings.env`, one `KEY=VALUE` per line, because launchd starts the harness
without your shell's environment. An idle harness restarts itself when that file changes, so an edit applies once no
story is running, and the log's `watching the active sprint` line shows the values in effect. The same variable set in
the environment wins over the file. The file refuses any other key, and a number that is not valid stops the harness
with the reason in the log. A model name is checked only when the first story runs.

| Variable | Default | |
|---|---|---|
| `FACTORY_MAX_PARALLEL` | 2 | Stories at once; each sandbox peaks near 5.5 GB |
| `FACTORY_CPUS` | 6 | CPU quota per sandbox, at most the Docker VM's CPU count |
| `FACTORY_POLL_SECONDS` | 120 | How often Jira and GitHub are polled |
| `FACTORY_MODEL` | `claude-opus-5-5` | |
| `FACTORY_HOME` | `~/.jclaw-factory` | Environment only; the LaunchAgent records it at install |
| `FACTORY_TICKET` | | Environment only: run these keys (comma-separated) for one round, then exit |
| `FACTORY_PLAN_ONLY` | | Environment only: print the plan for one round and exit, changing nothing |

## Serving several repositories

A second factory, in `multi/`, is being built beside this one (JF-1753). It serves several repositories, whatever their
language: each says how to build, check and test itself in a settings file of its own, and the factory's code names no
repository. Until JClaw moves to it (JF-1762), the factory described above works JClaw's stories, and nothing starts the
new one by itself. `multi/contract.ts` holds the types its parts meet at.

### The settings file

`.software-factory.json`, in the root of the repository (`multi/settings.ts`). The factory reads the copy committed on the
base branch of the operator's checkout, never a story's branch or an uncommitted edit, so a story cannot loosen the gate
that judges it. `multi/examples/leaveflow/` holds a whole one.

Some paths are always sensitive, whatever `sensitivePaths` says: this file, the file `container` names, its folder unless
that is the repository's root, the Dockerfile it names, and all of `.devcontainer/`, since the next stories' image is
built from them on your machine. So is `.sandcastle/`, where Sandcastle looks for settings of its own. While the base
branch's `devcontainer.json` cannot be read, the factory merges no story of that repository.

| Key | What it holds |
|---|---|
| `baseBranch` | The branch stories start from. It must be the one the [repository list](#the-repository-list) names, where the file was read. |
| `container` | The path of the `devcontainer.json` a story's container is built from |
| `setup` | The command that makes a fresh worktree ready, such as installing dependencies. `$FACTORY_CACHE` is a folder this repository's containers share, for a package manager's downloads. |
| `check` | The command for everything that is checked without a test: lint, types, formatting. A check that also fails on the base branch does not count, so leave out a part that is red there: it would hide the rest. |
| `tests` | One or more test commands, each with the keys below |
| `sensitivePaths` | What a human must read before it is merged: what runs on your machine or instructs an agent. From the repository's root, `*` within one name and `**` across folders; a folder takes in all of it. `package.json` is the one in the root, `**/package.json` every one. |
| `hosts` | The internet hosts the container may reach, over HTTPS. A leading dot means a host's subdomains. |
| `limits` | `memoryGb` and `cpus` of one container, and `commandMinutes`, the longest any one of these commands may run. A story waits while its `memoryGb` and those of the running stories are more than Docker has, so two at once need a Docker that holds both. |
| `tickets` | `{ "source": "jira", "project": "LF" }`, `{ "source": "github", "repository": "owner/name" }`, or a list of one of each |

| Key of a test command | What it holds |
|---|---|
| `name` | What the gate calls it, such as `backend` |
| `run` | The command that runs its tests and writes JUnit XML |
| `reports` | Where that XML lands, such as `build/test-results/test/TEST-*.xml` |
| `rerun` | Optional: how to run only some tests. `run` is the command, with `{tests}` where they go, and `each` is how it names one, from the XML's `{classname}`, `{name}` or `{file}`: `--tests {classname}` for Gradle. Without it, a rerun runs every test. |
| `select` | Optional, and only beside a `rerun`: a command that prints which tests the branch can reach, compared with the commit in `$FACTORY_BASE`, or that it deletes. It ends with a line `ALL` or `NONE`, or prints one test a line and nothing else, each as `each` would name it: `--tests ChatTest`. Send what a build says to stderr. The gate then runs only those. |

Every key is required but `rerun` and `select`, an empty `sensitivePaths` or `hosts` included, so that nothing is left
out by oversight. A missing, unknown or invalid value refuses the file, in one message that names the file, each key
and the reason.

Every command runs in the story's container. The file has no key for one on your machine: such a key is refused, and
the message points to the repository list.

### The repository list

`repositories.json` in the factory's own folder (`multi/repos.ts`) holds what a repository must not decide for itself:

```json
{
  "repositories": [
    { "name": "leaveflow", "checkout": "~/Programming/leaveflow" },
    {
      "name": "tool",
      "checkout": "~/Programming/tool",
      "baseBranch": "develop",
      "beforeMerge": "node bin/main-is-green.mjs",
      "afterMerge": "node bin/build.mjs",
      "landing": ["git switch develop", "bin/land {branch}"]
    }
  ]
}
```

- `name` is what the repository's folders, network and story keys are called: lowercase letters, digits and dashes.
- `checkout` is your clone of it. Its branches are read there, so what you have not committed is not seen.
- `baseBranch` is `main` when left out.
- `beforeMerge`, optional, is a command that runs on your machine, in the checkout, before the factory merges a story by
  itself: only an exit code of 0 lets the merge go on.
- `afterMerge`, optional, is a command that runs there after the factory merges a story.
- `landing`, optional, holds the commands with which you merge a story yourself, for a repository that has its own way.
  The factory never runs them: each story's review comment gives them in place of a rebase and a merge, with the story's
  branch for `{branch}`. A command that holds `{message}` is given only for a GitHub issue, with the line that closes it.

A repository whose entry or settings file is refused is skipped with the reason, and the others are served. So is the
second of two repositories that name the same ticket source, since each would build every story of it.

JClaw's own entry, in the checkout the factory runs from:

```json
{
  "name": "jclaw",
  "checkout": "~/Programming/jclaw",
  "beforeMerge": "node bin/main-build.mjs check",
  "afterMerge": "node bin/main-build.mjs landed",
  "landing": [
    "git worktree add .claude/worktrees/{branch} {branch}",
    "git -C .claude/worktrees/{branch} rebase --force-rebase --gpg-sign main",
    "git -C .claude/worktrees/{branch} commit --allow-empty --gpg-sign -m \"Merge branch '{branch}'\" -m \"{message}\"",
    "./jclaw.sh land {branch}"
  ]
}
```

So the factory merges nothing into JClaw's `main` while Jenkins' last build of it is red. No gate of a story runs Sonar,
and JF-1392 turned `main` red on one Sonar issue its gate could not see (2027-01-01).

In JClaw's container about 60 of its 19,938 backend tests fail on `main` too (2027-01-01), so the gate does not judge a
story by them. No sandbox starts there, which the tests of shell commands, coding runs and MCP servers need. And the
folder comes from your Mac, whose files stay readable whatever their mode, under a name in any letter case. So JClaw's
`sensitivePaths` name the code that builds a sandbox or decides what a confined program reaches, with its tests, and the
factory merges no change to it. Before you land one, run its tests on your machine.

### Folders and network

Each repository has folders of its own in the factory's home, under `repositories/<name>/` (`multi/folders.ts`):

| Path | What |
|---|---|
| `clone/` | The clone its stories are built in. It is made from the `checkout` in the list, and its base branch follows the checkout's at each poll. |
| `logs/` | Its stories' logs |
| `state/` | What the factory remembers about its stories |
| `caches/` | The folder its containers share, `$FACTORY_CACHE` in them |
| `board.json` | Its [board](#board) |

A missing folder or clone is made again at the next poll. A repository that cannot be made ready, because its log folder
is full or its clone is of another checkout, starts no story and says why, and the others' stories go on.

Each also has a Docker network and a gateway (`multi/network.ts`), named after the factory's home folder: for
`leaveflow` in `~/.jclaw-factory`, the network `jclaw-factory-net-leaveflow` and the container
`jclaw-factory-gateway-leaveflow`. The network has no way out but that gateway, which is locked down as
[today's](#gateway) is, reads the same `~/.jclaw-factory/.env`, and lets through the `hosts` of that repository's
settings file and no others. A change to `hosts` on the base branch replaces the gateway once none of the repository's
stories run. Only the gateways join the network they reach the internet through, `jclaw-factory-gateways`.

A story's container mounts its own worktree, its clone's `.git` and its repository's caches, so it holds nothing of
another repository. **Stories of one repository are not kept apart like that:** they share its caches and the objects
in its clone, so an agent that a hostile ticket or page has turned could tamper with a story beside it or after it.
Label `afk-merge` only where you trust every ticket the repository's stories come from. Its limits are those of
[today's sandboxes](#sandboxes-the-devcontainer-image), with the memory and processors its settings file names. Docker
also takes every capability from it and keeps `sudo` from working, since images made for development often have one
that asks for no password.

- **Pause one repository:** `docker stop jclaw-factory-gateway-<name>`. It starts no more stories, those running fail,
  and the other repositories go on. `docker start` resumes it. Pause and Resume in JClaw's Settings do it to all of them.
- **After you take a repository off the list,** its gateway stays up until you remove it:
  `docker rm -f jclaw-factory-gateway-<name>`, `docker network rm jclaw-factory-net-<name>`, and the folder
  `repositories/<name>`.
- **Check that two repositories stay apart:** `pnpm exec tsx multi/isolation-check.ts`. It runs containers of two made-up
  repositories at once, in a little over a minute and with no model call. Each must reach its own hosts, code and
  caches and none of the other's, and one that breaks must leave the other running.

### The container

A repository's stories run in its own dev container (`multi/image.ts`). The factory builds the `devcontainer.json` its
settings file names with the format's reference tool (`devcontainer build` from `@devcontainers/cli`, pinned in
`package.json`), language Features included. On top it puts a layer of its own (`multi/layer.Dockerfile`): git, Claude
Code and, where the image has no user but root, one called `agent`. `multi/examples/leaveflow/` holds an example.

- **Built from the base branch**, as committed in your checkout. A story that edits these files changes nothing in the
  container it runs in.
- **Built again** when something changes there in the `devcontainer.json`'s folder, its Dockerfile or its build context,
  anywhere in `.devcontainer/` if it uses a Feature kept in the repository, or when the factory's layer changes. A newer
  base image or Claude Code waits for that; to have it sooner, remove the image, such as `jclaw-factory-leaveflow-image`.
- **While it does not build**, no story of that repository starts or is merged. The reason is on the board, and the
  build's output in `image-build.log` in the repository's logs. The tool's build and the layer's are each stopped after
  60 minutes, or when the factory stops.

**What the factory takes from the file:** `image` or a Dockerfile (`build` with its `dockerfile`, `context`, `target` and
`args`), `features`, `containerUser`, `remoteUser`, `containerEnv` and `remoteEnv`. It leaves everything else out before
the tool sees it, and ignores what a Feature asks for beyond its installation:
- Rights: `privileged`, `mounts`, `runArgs`, `capAdd` and `securityOpt` give a container nothing.
- Commands: `initializeCommand` would run on your machine. `setup` in the settings file takes the place of
  `postCreateCommand` and the others.
- It refuses `dockerComposeFile`, since a story has one container, `build.options`, which could hand your machine's files
  to the build, and a Dockerfile, context or local Feature outside the repository, behind a symbolic link, or with a
  variable such as `${localWorkspaceFolder}` in its path. With `features`, it refuses any symbolic link in
  `.devcontainer/`: the tool could write to a file of your machine through one.

**The user** is `remoteUser`, or else `containerUser` or the image's own, and never root: in place of root it is the
image's user with id 1000. An image without `apt-get` must bring git, curl and bash itself.

**A variable** can hold `${containerEnv:NAME}` and `${containerWorkspaceFolder}`. `${localEnv:NAME}` is empty, or the
default it names: neither a build nor a container gets a variable of your machine's.

**What a build can reach.** It runs commands as root, in Docker, under none of a story container's limits. It has the
whole internet, the other containers on Docker's default network, and your Mac's ports, those open only to the Mac itself
included. It has no file of your machine but what the repository has committed, no Docker socket and no credential of the
factory's. So read a change to these files like a script you are about to run. The factory never merges a story that
changes the `devcontainer.json`, its folder, its Dockerfile or `.devcontainer/`. Name a script that is kept elsewhere, such
as one the Dockerfile copies in, in `sensitivePaths`.

**`setup`** then runs in each new container, in the root of the worktree and as that user. A story whose setup fails, or
runs past `commandMinutes`, does not start, and the error ends with the last 40 lines of its output.

`pnpm exec tsx multi/image-check.ts` builds an image with Docker from a file that asks for rights, and checks that
`initializeCommand` does not run, what the container gets, and `setup`. It takes about two minutes and no model call. Run
it before merging a new version of `@devcontainers/cli`.

### The gate

`multi/gate.ts` judges a story's branch with the commands of the settings file, run by `sh` in the story's container.
`multi/junit.ts` reads the JUnit XML the test commands write. Neither knows a language.

1. Whatever earlier commands left running in the container is ended, such as a server the agent started. So `setup` has
   to start again any service the tests need.
2. `setup` and `check` run. When the branch breaks one, it goes back for repair and no test runs.
3. Every test command runs, and then the tests that failed, again. One that passes the second time does not count. When
   the rerun ends with an error and names no failure, or leaves a test out, every test runs once more to settle it.
4. The commit the branch was cut from gets the same: its own `setup`, every test command, and its failures again. A
   failure counts unless the same test, by class, name and file, fails there both times. The result is kept, so the
   story's next gate does not run them there again.

A run that writes no report, an empty one or a cut-off one holds the story back. So does one in which no test ran, one
stopped at `commandMinutes`, and one that ends with an error though its report names no failing test. When `setup` or a
run breaks off on the base branch too, nothing can be judged, and the story stops with that reason.

**A command that ran the container out of memory stops the story too**, whatever its reports say, and the comment names
the command and the limit. The agent gets no repair round: it would look for a fault the story does not have. Raise
`limits.memoryGb`, then remove `afk-blocked`, and the story goes on with its branch. When the tests always fitted before,
look at the story first: it may be what needs so much.

A failure the base branch has too makes a run end with an error, and that can hide a run that also broke off before its
last test. So when such a run leaves out tests that the base branch runs, or skips a new one, they run again by name,
beside one that passed. The story is held back, and the reason lists the tests, if any of them runs, if that rerun ends
with an error, or if it does not name one that the run reported as skipped. Gradle reports a class whose process died
before its first test that way. Otherwise the story removed or skips them.

The ticket comment names the failures that did not count, and every test the base branch runs that the branch no longer
runs or skips. A test the story renames or moves is among them.

A command with a `select` runs only the tests the branch can reach, on both sides. The selection is made on the branch, so
the base branch runs the same ones. `NONE` leaves the command out, and the ticket comment says so. Where the selection ends
with an error, takes too long or prints nothing, every test runs.

What the gate needs of a repository's commands:

- **`run` goes on after a failure.** Tests after it are otherwise not judged, only named as no longer run. For
  cargo-nextest that is `--no-fail-fast`.
- **`run` reaches its last test on the base branch.** Where it names a failure there and then dies at the same test on
  both sides, the gate does not know of the tests after it.
- **Better still, no test fails on the base branch.** Behind such a failure the gate does not notice two things: new tests
  that no report names, when the run died after the last test the base branch has, and a process that dies in a test the
  story enables, which the report gives as skipped, as on the base branch. Fix the old failures or leave them out of
  `run`, and it notices both.
- **`run` runs the same tests on both sides, and at least one.** To run only what the branch can reach, use `select`: a
  `run` that picks by itself finds no change on the base branch.
- **`setup` can run again** in a worktree that has had it. It runs at the start of each gate, so a lock file the story
  forgot shows, and again each time the gate changes sides, since each side has its own dependencies.
- **A rerun of tests that pass ends without an error**, and so does one that is also asked for a test that no longer
  exists. Vitest, Gradle and cargo-nextest do both. A coverage limit that some of the tests cannot reach breaks the first:
  leave it out of `rerun`.
- **`each` finds every test, and names as few as the runner allows.** A test the rerun cannot find counts as removed. When
  `each` names a whole class, or without a `rerun`, a story that removes or skips a test beside one the base branch fails
  is held back, since every rerun ends with an error.
- **For Gradle with JUnit 5, `each` is the whole class**, `--tests {classname}`. Its filter does not match the `()` that
  the XML puts after a method's name, so `--tests {classname}.{name}` finds no test. A `rerun` that strips it still does
  not find the cases of a parameterized test, or a test with a `@DisplayName`.
- **No quotes around a placeholder.** Each value arrives quoted for the shell. For cargo-nextest, `rerun` is
  `{ "run": "cargo nextest run --no-fail-fast -- --exact {tests}", "each": "{name}" }`, with `reports` the file its
  `.config/nextest.toml` names under `junit`, in `target/nextest/<profile>/`.

### Instructions and review

The templates in `multi/prompts/` name no command or rule of any repository. `multi/instructions.ts` fills in each
repository's own: its commands, hosts and base branch from the settings file, and which of `AGENTS.md`, `CLAUDE.md` and
`CONTRIBUTING.md` stand in the root of the base branch, for the agent to read as its rules. A guide that a story's branch
adds or edits is no rule yet. A repository with none of the three is held to the conventions of its code.

A story is reviewed twice (`multi/review.ts`):

1. **By the agent that built it.** It lists each point it leaves unfixed as `dismissed` or `deferred`, with a rating
   (`none`, `low`, `medium` or `high` harm), a reason, and where the reason comes from: the ticket, the repository's
   rules, the code, or something it wrote itself, such as its spec. A point of medium or high harm counts as deferred
   even when the agent calls it dismissed. An agent that gives no list, or one that cannot be read, is asked once more,
   and the story fails when that answer is no better, drops a point or rates one lower: no answer never counts as no
   points.
2. **By a second agent**, which gets every one of those points and rules on it. It fixes the ones whose reason does not
   hold, and can rate a point higher than the builder did, never lower. A point the builder excused with its own spec
   reaches it open, without the excuse. A point it calls fixed names the commit that fixes it.

The code reopens a point, whatever the second reviewer says, when its only reason is the builder's own words, when it
has no ruling, or when it is called fixed by a commit that was not made since the point was listed. Open points go back
to the second reviewer once. The ticket comment then lists every point that is still open, deferred or dismissed, each
on one line with its reason, or says there is none. The code cannot tell whether a commit fixes what it is said to fix,
so the comment also names the commit of each point of medium or high harm that the second reviewer calls fixed. Those do
not hold a merge.

The factory does not merge a story that has a point still open, or a deferred one of medium or high harm, even when it
is labelled `afk-merge`. Settle the point and merge the branch yourself, or send the story back with a comment that says
what to fix. A rework answers for what its earlier submission left open, deferred or dismissed as well as for its own
list, so no point goes away unsettled. A story whose builder was cut off before it gave a list says so in its comment
and waits for you too.

Nor does it merge a story when a repair round changed or deleted a test the base branch already had. Such a round answers
a failed check, so the agent may have made the test easier to pass. JF-1291's took six time limits out of a test it had
nothing to do with. The ticket comment names each of these tests, whatever the story's label. Look at whether each still
fails when it should, then merge the branch yourself. A rework does not clear this: only a test that is back as the base
branch has it comes off the list. Tests are told by the names test runners look for and the folders they are kept in
(`multi/changed-tests.ts`), so tests written inside the file they test, as in Rust, are missed. In every story the second
agent also compares each changed test with the base branch's.

A story that BMAD builds has templates of its own, with the same rules and the same list at the end.

### Stories that BMAD builds

As [today](#a-storys-path), a story labelled `bmad` is built by BMAD, and so is one the planner judges to need a spec, unless
it is labelled `no-bmad`. BMAD writes a spec first, then builds from it (`multi/bmad.ts`).

BMAD is no dependency of the factory's. It is the one installed in your checkout: the folder `_bmad/` and the skills
`.claude/skills/bmad-*`, at least `bmad-build-auto`. The factory keeps a copy of the installed version in the repository's
`state/`, mounts it read-only in the story's container and copies it from there into the worktree, where git must ignore it.
The container needs `uv`, and Python 3.11 or newer, for BMAD's own scripts.

The spec stays as `<story>-spec.md` among the repository's logs, and no part of it reaches the branch. The review comment
names it and says why BMAD built the story.

In a checkout without BMAD, a story labelled `bmad` is not started, and a comment says how to have it built plain. One the
planner would give to BMAD is built plain, and its review comment gives the planner's reason.

### Tickets and story keys

A repository's stories come from the Jira project, the GitHub repository or both that its `tickets` names
(`multi/intake.ts`), under the rules above: the `afk`, `afk-merge`, `afk-blocked`, `wont-do` and `no-afk` labels,
epics, blockers, claims, and [on GitHub](#github-issues) only your own labels. A label on a ticket of any other project
does nothing, even in an epic of a served one.

Inside the factory a story's key starts with its repository's `name`: `leaveflow-LF-5`, or `tool-GH-15` for issue 15 of
that repository. Its branch is `agent/leaveflow-LF-5`, and its logs, its file in `state/` and its row on the board carry
the same key, so two repositories can each have an issue 15. On the ticket itself nothing is renamed.

Access is the factory's, not a repository's. All Jira projects are on the Jira `jira.env` names. `github.env` holds one
`GITHUB_TOKEN`, limited to the repositories served, with Issues read and write; `GITHUB_REPO` is not read here.

A Jira project needs the statuses To Do, In Progress and Done. The factory asks Jira once, when it first reads the
project, whether it has the other two things it uses, so restart it after changing them:

| The project has | With it | Without it |
|---|---|---|
| A Review status, in the workflow of every issue type but epics and sub-tasks | An offered story moves to Review labelled `afk-review`. A merged one stays there labelled `afk-merged`, until you move it to Done. | An offered story stays In Progress labelled `afk-review`: that label is your review queue. A merged one goes to Done, having nowhere to wait, whether the factory or you merged it. |
| Sprints, meaning a scrum board that shows it | Only stories in an active sprint are taken, and none between sprints. | Every To Do story labelled `afk`, or in an epic that is, is taken, in rank order. |

Either way a story is taken only from To Do, so one waiting for your review is never built again: to send it back, move
it to To Do with a comment.

Blocks links work across the repositories. A blocker clears once it is Done, or in Review with its work on the base
branch of the repository that holds it. One in a project no repository names clears only when it is Done.

A source that cannot be read (an outage, a missing or refused token, no answer within a minute) is tried again at the next
poll. Until then none of its stories starts, merges or leaves the board. A repository's other source carries on, and so
do the other repositories.

### Running it

`multi/main.ts` runs the factory in a terminal; `multi/loop.ts` is the loop, and `multi/story.ts` one story's path. It
needs today's [setup](#setup-on-a-mac) but not its LaunchAgent: `.env` and `jira.env` (or `github.env`) in
`~/.jclaw-factory/`, and `pnpm install --frozen-lockfile` in `.sandcastle/`. Then add the repository to the
[list](#the-repository-list), with its settings file and `devcontainer.json` committed on its base branch.

**One named story.** From `.sandcastle/`:

```bash
FACTORY_TICKET=leaveflow-LF-26 pnpm exec tsx multi/main.ts
```

The name is the repository's `name` and the ticket's key; commas separate several. The ticket must be To Do, and needs no
label or sprint. The factory opens only the repositories named, starts only those stories, merges none, and ends when they
have. One that waits for a slot starts when one is free. When a story could not start at all, say because of an open
blocker, or because another that changes the same file now waits for your review, the last line names it and the exit code
is 1.

**Every story labelled `afk`:** the same command without `FACTORY_TICKET`. It looks at the tickets every
`FACTORY_POLL_SECONDS` (120) and works `FACTORY_MAX_PARALLEL` stories at once (2), all repositories together, or as many
as [Docker's memory](#the-settings-file) holds. These and `FACTORY_MODEL` come from the shell or from
[`settings.env`](#settings). `FACTORY_CPUS` has no effect: each repository's settings file has its `limits`.

**Under launchd,** once `~/.jclaw-factory/repositories.json` is there: today's LaunchAgent (`install-agent.sh`) then starts
this factory in place of today's, from its next start on. It ends when nothing runs and its code on `main` or
`settings.env` has changed, and launchd starts it again with the change.

**Switch from today's factory** only once it holds no story. The two name branches differently (`agent/JF-26`,
`agent/jclaw-JF-26`), so neither goes on with what the other built. First take the `afk` label off what has not started,
or leave today's factory to finish it. Then merge or hand back each ticket labelled `afk-running`, `afk-blocked` or
`afk-review` that is not Done. Then write the list and restart the agent (`launchctl kickstart -k
gui/$(id -u)/com.jclaw.factory`).

**Go back** the same way: take the list away. This factory starts nothing more, ends once its running stories have, and
launchd starts today's.

**Stop it** with Ctrl-C. Its stories' containers go with it, even when it is killed; the gateways stay up. When its
repository is next opened, a story it was working on goes back to To Do with a comment. Then it goes on with what its
branch has, and one whose build was done is not built again. To go on with a named story, name it again. What the
repository's own commands were writing is dropped, but a tracked file the agent had not committed is yours to judge: the
story stops, and its comment names the file and the folder.

**Beside today's factory.** The two share the credential files and nothing else: this one's folders are under
`repositories/`, its lock is `repositories/factory.pid`, and its containers, networks and images have names of their own.
While today's runs, it refuses a repository whose tickets are today's, the Jira project JF or the `GITHUB_REPO` of
`github.env`, since both would claim its stories, and today's does not start beside it. Neither counts what the other's
containers use, so leave Docker the memory for both.

**Where to look.** The terminal shows each phase, and why a repository starts no story: a fault in one leaves the others
going. `repositories/<name>/logs/` holds each story's logs and, once it is offered for review, `<story>-report.json`.
`served.json` in the factory's folder lists the repositories it serves, each with its board, and those it refuses, each
with the reason.

A story takes [the path described above](#a-storys-path), with these differences:

- **What the agent changed and did not commit goes back to it.** The branch does not have it, and the gate would judge it.
  A new file it never added to git is not noticed, and what `setup` and the tests write in tracked files is dropped.
- **A branch with a merge commit goes back to it, to be rebased**, and is never merged: the rebase before a merge leaves out
  such a commit, with every change made in it.
- **A merge waits while `beforeMerge` says no**, or cannot be run. The factory asks it again at each poll, and once more
  after a second gate, which can take longer than a build that turns red. The story's ticket says once what the command
  printed; a GitHub issue, which can be public, only says that it waits. A story you land yourself is not held.
- **A merge** goes to the base branch of your checkout, and pushes nothing. `afterMerge` runs after it, without holding up
  the loop. An exit code of 0 or 1 settles it, and with any other it runs again at the next poll, so a command that can
  never work must not end with another.
- **Lessons** are kept for each repository, in `state/lessons.md`.
- **On GitHub**, the review comment counts the defects the story found elsewhere and does not describe them, since an issue
  can be public. The report has them, and each is filed in Jira when the repository's `tickets` names a project there too.
- **A rework needs your copy of its branch free.** A story sent back while its branch is checked out in your checkout, or
  holds commits of your own, stops before anything is built, and its comment says what to do.

**Check it:** `pnpm exec tsx multi/loop-check.ts` starts and stops the real factory on two made-up repositories, one
TypeScript with Vitest and one Python with pytest, with made-up tickets and a program in the agent's place. It takes about
two minutes and no model call, after a first run that downloads 5 GB of images. It covers what `pnpm run check` cannot:
stories of both at once in real containers, a planted fault caught in each, a broken settings file, a kill in the middle of
a gate, and a merge in each. Run one at a time: its containers have the same names at every run.

**Check that BMAD can build a repository's stories:** `pnpm exec tsx multi/bmad-check.ts <repository>`, for one on your
list. Its container must get the checkout's BMAD, whose skill must carry the factory's instructions there, with no change
that git sees. No model call.

## Checks

- `pnpm run check`: typecheck plus the offline logic checks, `check.ts` and every `multi/*.check.ts`. One of the latter
  imports `multi/check-home.ts` first, which gives it a throwaway `FACTORY_HOME`.
- `pnpm exec tsx sandbox-check.ts`: live check of a sandbox's `.git` lockdown and limits, and of hook-free git on the Mac.
- `pnpm exec tsx gateway-check.ts`: live check of the gateway, egress and route allowlist. It spends one small model call.
- `pnpm exec tsx bmad-check.ts`: live check that a `bmad` story's sandbox gets BMAD, that BMAD renders there with the factory's
  overrides, and that the tree stays clean. No model call.
