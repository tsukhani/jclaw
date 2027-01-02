# Process sandboxing

The capability table in [capabilities.md](capabilities.md) says which classes may start a process; this says what one can reach once
started. Every process JClaw spawns that can be steered by model output goes through
`app/tools/HarnessSandbox.java` — one class holding both platform profile builders, so the
coding-harness boundary and the native-tool boundary cannot drift apart:

- **macOS** — `sandbox-exec -p '<inline Seatbelt profile>'`: allow-default, deny all writes,
  then grant back the write root, any caller-passed allowances, `/private/tmp`,
  `/private/var/folders` and `/dev`;
  deny reads of `~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.config/gcloud`, `~/.kube`, `~/.netrc`, and
  reads and writes of JClaw's `data/`, `certs/`, `conf/`, `logs/`, backup and kept-skill-files
  directories and of the workspace root's `.skill-staging/`, where JClaw builds an agent's copy of a
  skill before renaming it into place (JF-406), and `.mcp-runner-files/`, a loosened MCP server's own
  runner files (JF-731), and of JClaw's own `.git` and `.claude` (`utils.SandboxHiddenRoots`),
  reopening a write root or allowance beneath one, but no allowance a link leads there (JF-1515, below).
- **Linux** — `bwrap --ro-bind / / --tmpfs $HOME --bind <writeRoot> <writeRoot>`, then a tmpfs
  over each of those JClaw directories: the visible
  filesystem is built from nothing, so secrets are *absent* rather than merely denied. Mount
  order is load-bearing: bwrap applies mounts in argument order and a tmpfs over an ancestor
  hides every earlier bind beneath it, so the `$HOME` tmpfs must precede the write-root bind
  (the workspace lives under `$HOME` on every non-container install).
  `HarnessSandboxTest.linuxBindsTheWriteRootAfterTheHomeTmpfs` pins that order on every host.
  Allowances follow the write root as `--ro-bind-try`: readable here, but writable on macOS.

A run either key below confines also signals nothing outside it and attaches to no JVM but the ones it starts. On macOS
LaunchServices starts no app for it, no screen session started outside runs a command for it (JF-712), and it reaches a
Unix socket outside it only where its harness declares one and at name resolution's; on Linux the sockets under `/run`
and `/var/run` are gone (JF-682, JF-695, below).

**No variable the model sets changes how a sandbox's first process loads (JF-707).** bwrap runs outside the sandbox it
builds, and one that is not setuid, as Ubuntu and Debian ship it, runs the dynamic loader there first: a library the
model named in `exec`'s `env.LD_PRELOAD` loaded in bwrap with JClaw's reach (measured in the dev image, bubblewrap
0.11.1 as uid 1000: from a custom agent's `exec` and from the Main Agent's under `shell.sandbox`, the library created a
file in `data/`, which the sandbox hides). So every bwrap JClaw starts with an environment the model sets, the Main
Agent's fence and a stdio MCP server's (below), a custom agent's `exec` and the Main Agent's under `shell.sandbox`,
starts with JClaw's own values of the loader variables (`SubprocessEnv.isLoaderVariable`) and of a shell's start
variables, and `/usr/bin/env`, inside and just ahead of the command, sets the command's own and unsets JClaw's others
(`HarnessSandbox.withStartVariablesInside`, through `wrapMainFence`, `wrapMcpServer`, `wrapCustomAgentShell` and
`wrapKeyConfinedShell`). The command still gets every variable it was given, under a setuid bwrap too, whose loader
drops them from bwrap and so from the command. No other process JClaw starts in a sandbox takes a variable from the
model: a coding harness gets JClaw's environment and the names `HarnessModelBinding.env` fixes, a script `HOME` and
`TMPDIR`, and the two ffmpeg runs JClaw's environment without the names `SubprocessEnv.isSensitive` matches
(`services.transcription.FfmpegProcess`, JF-738). On macOS nothing changes: `sandbox-exec` is a platform binary,
into which dyld loads no `DYLD_` library and to which it passes none on, and the `/bin/sh` every `exec` starts drops
them unconfined too (measured on macOS 27.2.1 with SIP on). `ShellExecSandboxTest.onLinuxALibraryTheModelPreloadsLoadsOnlyInsideACustomAgentsSandbox`
and `onLinuxALibraryTheModelPreloadsLoadsOnlyInsideTheShellSandbox` drive the route, each with an unconfined control.

**On macOS no confined process clones a folder above a hidden one (JF-1565).** JClaw hides a folder by its path, and
`clonefile(2)` copies a folder with all it holds in one call. So each Seatbelt profile, whichever wrapper builds it, has one
`(deny file-clone …)` that names every folder above one it hides, the home folder's secrets included where it hides them
(`HarnessSandbox.macFoldersAboveStayUncloned`). Seatbelt compares a folder's real path, so a link to it, another letter
case, its name under `/System/Volumes/Data` or `/.vol` and an open descriptor are refused alike, and a folder missing as the
run starts is covered once it is made. The rule names those folders and not every folder: `uv sync` and `bun install` clone
whole folders out of their caches, and both fail where that is refused (measured, uv 0.9.9 and bun 1.3.14). `cp -c`,
`cp -Rc` and `ditto` go file by file, so they still work. Of a folder that holds a hidden one, `cp` copies the rest and
reports the hidden one, and `ditto` stops there with an error, leaving out what comes after it, as it does under the read
rule alone (measured). `file-clone` is no part of `file*`, so no grant reopens it whatever the order (measured on macOS
27.3), and a volume's root needs no rule, since macOS clones none. A profile that names an operation macOS does not know
does not load, and JDK 25 needs macOS 11. The operation lists published for macOS 10.14, 10.15, 14 and 15 have
`file-clone`, and a profile published for `sandbox-exec` on macOS 11.5 names it (read, not run; no list was found for 12
or 13).
`SandboxFolderCloneTest` runs each wrapper on macOS and pins the rule's text on any system.

**And on macOS what a sandbox hides by its path stays at that path (JF-1574).** The folders the clone rule names may not
move either, and no mount may cover one. Every profile but a script's, which writes its own scratch folder alone, has a rule
on each folder above a hidden one, up to the root (`HarnessSandbox.macStayInPlace`): it may not be renamed, exchanged with
another, removed or covered by a mount, nor made while it is missing. The Main Agent's fence, a stdio MCP server's and a
coding run's have that rule on the workspaces folder itself too, which they write in, and on the folders above each read-only
one. Every macOS wrap but a script's adds it for each link JClaw follows to a folder of its own or to the shared skills
(`macOwnLinksStayInPlace`), which JClaw's next start follows again (JF-1611, below). `HarnessSandbox.Way` walks such a
path one name at a time and keeps every link on it, each by the name Seatbelt matches, and every folder a link's target
goes into and out of again with `..`: those stay too. JClaw takes the `..` out of a path the operator configures before it
opens it (`WorkspaceFiles.workspaceRootAsNamed`, `DatabaseService.backupsDirAsNamed`,
`SkillLoader.globalSkillsPathAsNamed`), so it opens the folder the rules name.

The rule names the folder alone, so what is in it is made, renamed and deleted as before. `rename`, `renameat`,
`renameatx_np` with `RENAME_SWAP` or `RENAME_EXCL`, `rmdir`, and a rename by a relative path or through a link,
`/System/Volumes/Data`, `/.nofollow` or `/.vol` are all refused. On a file system that ignores letter case, as a Mac's does
by default, a rename to another letter case or Unicode form of the same name goes through, and Seatbelt matches the new
spelling as well: what was hidden stays hidden, and the folder still stays. On one that tells letter cases apart, such a
rename is refused like any other. All of this was measured on macOS 27.3. The cost is that no such command can move the folder
the operator keeps JClaw in, nor one above it, and that a command starts 1 to 3 ms later, most of it to find the links
(measured on a busy Mac, at load averages of 46 to 140).

Seatbelt's `file-write*` does not cover a mount, so each rule that keeps a folder unchanged names `file-mount` beside it
(`MAC_ANY_CHANGE`). A fenced command still mounts over a folder it may otherwise change, and a confined run or a script over
none, its own folder included. A disk image opened with no folder named still opens under `/Volumes` for each of them. A
service of macOS's mounts an image, unlike the file system `mount_devfs` mounts, so `MacFolderPlaceTest` tries both.

An operator may keep the workspaces folder or another of JClaw's behind a link, and may change that link while JClaw runs,
so JClaw refuses no command for one it finds there (the agent's decision of 2026-12-27, delegated by the operator).
`MacFolderPlaceTest` runs the three fences, a confined coding run, an approved edit of JClaw, a custom agent's command and the Main Agent's under
`shell.sandbox` in the real sandbox, with a stand-in for the install.

**An allowance that a link leads into a hidden folder is not opened (JF-1515).** An allowance is opened below a hidden
folder only where its path as written lies there, as a harness's `~/.claude` does in a home folder kept inside one (a
link in the home folder's own path does not count), or where its link leads into the run's own write root, which the run
sees anyway. Any other that leads through a link to or into a hidden folder, or a `DENY_READ_HOME` secret, is left out of
the bwrap argv and of the Seatbelt profile alike, a custom agent's `shell.sandbox.homeReads` folder on Linux included.
`HarnessSandbox.Allowances` resolves each allowance once per launch, and the link check, the binds, the reopened folders,
`confinedLinuxLock` and `homeSecretMasks` all take that one path. Only the macOS write rule names the path as written:
were it to follow a link, a run that swapped its own state folder for one would choose what the next run writes
(measured).

A coding run that would open such a path is refused with the path and what to change
(`Allowances.linkedStateRejection`), an approved edit of JClaw before the operator is asked: started without its sign-in
or settings, a harness would not say why. Batch mode opens no state (`SubagentAcpRunner.stateOpenedAtStart`), so a link
there refuses nothing. `HarnessStateLinkTest` runs each case confined on both platforms.

**A coding run is refused a folder that is, lies in or holds one of the home folder's secrets (JF-1538).** Under
`subagent.acp.sandbox`, `HarnessSandbox.refuseFolderOfHomeSecret` compares the run's folder with each `DENY_READ_HOME`
secret, whether or not the secret exists, so the home folder, `~/.config` and every folder above them are always refused:
the operator's ruling of 2026-12-27, over starting such a run with the secret hidden. Where a secret is reached through
links, the place they lead to is refused in the same way, and so is a folder that holds one of the links. Two paths are the
same where the file system says so, and a missing name is compared in the spellings macOS treats as one. The reason names the
folder, the secret, each link and what to use instead: a folder of the run's own, such as a project folder.
`refuseBeforeFolderIsMade` asks before the folder is made and `wrap` again at the launch, ahead of the link check below. A run's
own folder lies below its parent folder, so the home folder still works as `subagent.acp.workdir`. A secret inside a path a
harness declares is hidden (`homeSecretMasks`), though no harness declares one that holds any. The check takes about 1 ms
(macOS, a folder 12 levels deep). `CodingRunHomeSecretsTest` runs it on both platforms, over a stand-in home folder, and on
Linux shows that a run does not start once its folder, or its harness's, leads to a secret by the time bwrap binds it
(`LockedMountCheck`, below; JF-1491).

**A coding run whose folder a link leads into a hidden folder is refused (JF-1528).** Under `subagent.acp.sandbox`,
`HarnessSandbox.wrap` compares where the run's folder leads with the path that names it (`CodingRunFolders.asNamed`: the
run's name under `subagent.acp.workdir` or `<workspace>/<agent>/coding`), since `CodingRunFolders` may follow a link
before it hands the folder on. Where a link makes the two differ and the folder lies in a hidden folder or a
`DENY_READ_HOME` secret, the run is refused in every mode, with that path and what to change. A folder written below a
hidden one, a home folder reached through a link and a link to an ordinary folder all work. So does another spelling of
the same path, which is no link: macOS opens a name in another letter case or Unicode form, and where the two paths
differ, `SandboxHiddenRoots.spelled` gives the one as its folders list it, for a harness's state too. A hidden folder in
JClaw's own is another matter (JF-1574, below). The folder is
resolved once per launch, and the check, the Linux bind, the reopened folder and `confinedLinuxLock` take that one path;
the macOS write rule names the folder as `CodingRunFolders` gave it. An approved edit of JClaw needs no such check: it
works in the checkout, which holds hidden folders and so is never reopened below one. `AcpWorkdirTest` runs each case
confined.

**So is one whose folder a link leads to JClaw's own program (JF-1545).** The same check refuses a run whose folder leads
through a link into a folder JClaw's program runs from, or to one that holds such a folder:
`HarnessSandbox.ownProgramFolders`, which the Main Agent's fence keeps read-only too, is the application folder, on a source
checkout, a bundle and the Docker image alike, the Play framework and `~/.gradle`, and `JavaRuntimeService.runtimeFolders`
adds the Java JClaw runs on, which the operator may keep anywhere. A run's default folder and a link to an ordinary folder
both work. A link that cannot be followed is refused, since nothing says where the run would write
(`SandboxHiddenRoots.resolved`). These folders, and the hidden ones above, are compared as the home secrets are (`isIn`): by
what the file system says, and a missing one by its name in every spelling macOS takes. `SandboxHiddenRoots.canonical` gives
a folder of macOS's data volume the name it has at the root, which is the one Seatbelt matches. `isIn` asks about the folder
and each one above it, so it knows such a folder by a second mount of it, or of one that holds it, but not by a mount of a
folder inside it alone. That takes a mount made by whoever runs the host, such as one host folder mounted at two paths of a
container.

**And so is one whose folder is or holds one of JClaw's own, link or no link (JF-1574).** The same check compares the run's
folder with each of those program folders, with each folder hidden from the run, and with each link on the way to one and each
folder that link's target passes through (`HarnessSandbox.refuseFolderOfJclawsOwn`), and the reason says to give the run a
folder of its own. Keeping the folders above a hidden one in place would not do here: the run may write in its own folder, so
JClaw's program would still be the run's to change. A project beside JClaw's folder works, with the folder that holds both as
`subagent.acp.workdir` and the project as the run's folder. An approved edit of JClaw works in the checkout and is not judged
here: its own fence keeps what it may not change. This is the agent's decision of 2026-12-27, delegated by the operator, and
follows the operator's ruling on a home secret above. `CodingRunFolderLinkTest` runs it on both platforms.

**A folder inside one of the program folders is refused too (JF-1574).** This is the operator's ruling of 2026-12-27, since
JClaw runs its program outside any sandbox; JF-1545 had refused only what a link leads there. The folder is judged by its
real path and as it is written, so a link in `app/` does not help, whether it leads to a project elsewhere or to an agent's
own folder. One that leads to the workspaces folder itself, or to a folder that holds it, does: the path as written then
goes through the workspaces folder too, and the run works in the same folder as by its usual name. What the workspaces
folder holds is allowed, since that folder lies in JClaw's own on an ordinary install: each agent's coding folder, a
subagent's run in its parent's workspace, and a link from there to a project elsewhere. Where the workspaces folder itself
is or holds a program folder, it allows nothing in that one. The reason says to point `acp.workdir` at another folder or to
clear it. A hidden folder outside the program folders, as a backup folder kept elsewhere is, still gives a run a folder
written below it. A test that starts a confined run in the checkout therefore points `jclaw.workspace.path` or
`Play.applicationPath` at a stand-in.

**So is one whose folder a link leads to another agent's workspace (JF-1567).** By the operator's ruling of 2026-12-27, no
agent works in another's workspace through a link. `HarnessSandbox.linkedWorkspaceRejection` asks `otherAgentsWorkspace`
(JF-1569, below), as a shell's check does, so a folder that holds such a workspace, or a link on the way to one, is refused
too, whether or not the workspace is made yet. It refuses four more places a link may lead a run to:

- a folder that holds the agents' workspaces, the workspaces folder itself included;
- the agent's own workspace as a whole, and, where that workspace is itself a link, a folder that holds the place it leads
  to or a link on the way there, since a run could put another folder in its place;
- a folder directly in the workspaces folder, also one that is nobody's: a new agent takes the folder of its name with what
  it holds. An ordinary folder deeper in the workspaces folder, or outside it, works;
- for a custom agent's run, a copy of a built-in skill in the agent's own workspace, a folder in one or a folder that holds
  one, since only the Main Agent may change those (JF-392, below). Where the copy, or `skills/`, is itself a link, the folder
  it leads to counts as the copy, and a folder that holds a link on the way there is refused too (`Way.heldBy`). Where
  the agent has no copy, a folder at that name or in it is refused, in any letter case, as the file tools refuse it
  (`WorkspacePathGuard.isInBuiltInSkill`); a `skills/` that holds no copy works.

Any other folder of the agent's own workspace works behind a link, also one that another agent's workspace is a link to: the
other agent is the one refused there. The workspace is that of the root of the run's agent (`HarnessSandbox.RunFolder`), so
a subagent works in the one it shares. The Main Agent's runs are held to all but the last of these, as its shell is under
`shell.sandbox`: the key asks that a run write in its own folder alone, whichever agent starts it. None of this, the
built-in skills included, is asked where no link leads the run to its folder: `subagent.acp.workdir`, which applies to every
agent's runs, may name a workspace or a folder in one. Only a run behind a link has the other agents looked up.
`CodingRunWorkspaceLinkTest` runs these cases confined on both platforms, and on macOS alone those of a folder named in
another spelling or by its path on the data volume. That a hidden folder is told by what the file system says is tested on
macOS alone. No test mounts a folder a second time, which was checked by hand on Linux.

**A refused run leaves no folder behind.** `CodingRunFolders.open` follows the links on the way to a run's folder once, has
`HarnessSandbox.refuseBeforeFolderIsMade` judge a confined run at that path (where the folder and the harness's state lead,
whether this system has a sandbox, and on Linux whether bwrap starts), and only then makes the folder, at that same path.
`wrap` judges the first two again at the launch, so a new reason to refuse a run for its folder goes in both. What only the
launch refuses, a run left unconfined whose fence cannot start included, loses the folders that were made for it, unless
they hold something by then (`CodingRunFolders.Folder.removeMade`). A run that `LockedMountCheck` stops (below) has been
launched by then: it fails and keeps its folder. In `batch` and `json` mode its error says why; over native ACP it may say
only that the harness ended, since the SDK can stop reading a harness's errors once it has. `CodingRunFolderLinkTest` runs
each case confined, with a stand-in for JClaw's folder and, for the check, one that ends as the check does.

**JClaw makes and removes that folder through the folder above it, held open, never by its path.** JClaw is not sandboxed,
another process may put a link on the way between any two calls, and even `toRealPath` looks up one name after another. So
`CodingRunFolders` opens the folder above by going down from the first folder JClaw's user could change, checking at each
step that it opened a folder and no link (`held`), makes the new one under a name nothing else has, fails the run when that
name is not in the open folder, and only then renames it to its own there (`SecureDirectoryStream.move`). Above the first
folder that user owns or can write in, none of its processes can put a link, and JClaw may be allowed to pass through a
folder there and not to read it, as some systems keep `/home`. A folder from there down that JClaw cannot read fails the
run, sandboxed or not, with a reason that names it. It removes only an empty folder whose key is that of the one it made
(`SecureDirectoryStream.deleteDirectory`, which refuses a file). Where Java cannot hold a folder open, as on Windows, the
folder is made by its path and never removed. `CodingRunFoldersTest` swaps a folder on the way for a link while each runs.

Two independent tri-state keys drive it, both `false` by default, both accepting
`true` (confine every run) or `untrusted` (confine only runs whose origin channel is not the
operator's own web chat or voice mode):

| Key | Covers | Write root |
| --- | --- | --- |
| `subagent.acp.sandbox` | ACP coding-harness processes | the run's session directory |
| `shell.sandbox` | `main`'s `exec` (`/bin/sh -c`, for `main` and its copies), `diarize_audio`'s ffmpeg extraction, and `LlmAudio`'s ffmpeg transcode of an audio attachment | the agent's resolved workspace for `exec`; the temp directory for the two ffmpeg runs, with the workspace root (`diarize_audio`) or the source file's directory (`LlmAudio`) as an allowance |

They are separate on purpose: confining a coding harness is not the same operator decision as
confining every shell command. Neither key is seeded into the Config DB — an absent key already
means "off", so both are documented in `conf/application.conf` and left unset. A third,
`shell.sandbox.network` (`allow`, the default, or `deny`), cuts the network of a run `shell.sandbox`
confines (`--unshare-net`; `(deny network*)`), and every custom agent's `exec` even while `shell.sandbox` is off; it never reaches a coding harness, which needs its model's API.
A fourth, `shell.sandbox.homeReads` (unset by default), lists folders under `$HOME`, comma-separated, that a
custom agent's `exec` may read read-only, for a toolchain whose files sit outside the `PATH` folders (a `python3`
wrapper in `~/.local/bin` over `~/.local/share/uv`): `HarnessSandbox.extraHomeReads` feeds them to
`homeReadReopens` on macOS and to `linuxArgv`'s `--ro-bind-try` allowances on Linux. The secret folders and
JClaw's own directories stay denied last, and `rejectionFor` refuses a value that is relative, outside `$HOME` or inside a
secret folder. Nothing is reopened by following a `PATH` entry's symlink or wrapper; the operator names the folder
(the model of Claude Code's `allowRead` inside a `denyRead` and Codex's per-path `read` entries).

**Folders the operator gives one custom agent (JF-1684).** `agent.<name>.folders` is a JSON list of
`{"path", "access": "read" | "change"}`, edited on the agent's page and unseeded. `tools.AgentFolders` reads it for `exec`
and the file tool alike, so the two cannot disagree; a subagent takes its root's. `HarnessSandbox.judgeAgentFolder` judges
each entry when it is saved and again at every use, and refuses one that is, lies in or holds a hidden root, an agent's
workspace, the shared skills, the program, its Java or a `DENY_READ_HOME` secret, whether or not the secret exists yet. It
refuses a link too, rather than follow it: an agent that may change the folder a link is in would choose what it is given
next. For the same reason a run cannot replace a folder it may change: a mount point on Linux, `macStayInPlace` on macOS.
On Linux the folders are bound, an outer one first, right after the write root and ahead of the program lock's pins, some
of which lie in one, and `confinedLinuxLock` keeps the locks in a folder the run may change. An allowance that holds one,
such as a `shell.sandbox.homeReads` folder, goes in ahead of it, or it would cover that folder read-only. They count on the operator's
own turn only (`DangerousActionGate.onOperatorsTurn`), `exec`'s included. Coding runs, stdio MCP servers and the
`documents` tool do not take them.

**Custom agents are always confined (JF-165).** `ShellExecTool.confinement` walks the agent's
`parentAgent` chain with `WorkspaceFiles.workspaceOwner` (32 hops). Only a walk that ends at a
parentless `main` is main-rooted and follows `shell.sandbox` byte for byte; any other agent, and a
chain the walk gives up on, runs through `HarnessSandbox.wrapCustomAgentShell` whatever the key
says, writing only to `AgentService.workspacePath(agent.name)` (a copy writes its root's workspace),
with the confined package caches. On Linux that is the same `linuxArgv`, which already hides
`$HOME`, with `--unshare-user` whoever runs it and runtime folders of its own (both below). On macOS
the profile also hides the home folder, in this order:
today's lines through the write grants; `(deny file-read* (subpath "<home>"))`; the workspace
reopened for reading; each PATH reopen; `(allow file-read-metadata (literal …))` for `<home>` and
every directory between it and a reopen, so a `stat` of them works; then the hidden-root denies, the
reopen beneath a hidden root for the write root only, followed by the metadata of each folder from
that root down to it, and the `DENY_READ_HOME` denies. BSD `mkdir -p` `stat`s every existing
component of an absolute path, so without those metadata grants it fails in the run's own workspace
("Operation not permitted"), while `getcwd`, `pwd -P` and `realpath` resolve either way. Under the
home folder the first set already covers the workspaces folder; outside it only the second does
(JF-561). `main` under `shell.sandbox` and a confined harness run get the second set alone, wherever JClaw lies,
because their profile never hides the home folder: their write root beneath a hidden root (a workspace root in
`data/`, or a folder in it) could not `mkdir -p` in itself without it (JF-598). An allowance beneath one is reopened
without the folders above it. Seatbelt's precedence, measured: among rules that name operations by wildcard (`file-read*`,
`file-write*`) the last that matches wins, so a PATH reopen above `data/`, `certs/` or `~/.ssh` never
reopens them; but a rule naming one operation outranks a `file-read*` rule whatever their order. An
earlier `(allow file-read-metadata (literal X))` survives a later `(deny file-read* (subpath X))`, and
gives back `stat` but not a listing; an earlier `(allow file-read-data (literal X/f))` reads `X/f`
through it; an earlier `(allow file-read* (literal X/f))` does not. `HarnessSandbox.homeReadReopens` picks the reopens from
JClaw's own `PATH` (`SubprocessEnv.filteredHostEnv()`), never from a `PATH` the model passes in
`exec`'s `env`: an entry qualifies when it is absolute and strictly below `<home>` on a segment
boundary, plus its canonical path when that differs and is also below `<home>`.
`HarnessSandboxTest.macProfileForACustomAgentHidesTheHomeFolder` pins the full text.

A custom agent's hidden roots are JClaw's state folders plus every agent's workspace and the shared
skills folder (`HarnessSandbox.customAgentHiddenRoots`, JF-391), with its own workspace reopened beneath
them on both platforms. Hiding the home folder covers those two only while JClaw lives inside it, and the
container image installs JClaw at `/app` with the home folder at `/root`. Measured in a throwaway
container of the published image under `seccomp-bwrap.json`, with the argv the compiled class built:
before the fix the run read another agent's workspace and `skills/`; after it both are refused for reading
and writing, while its own workspace is read, written and resolved by `pwd -P`. On macOS,
`HarnessSandboxTest.macACustomAgentOutsideTheHomeFolderReachesOnlyItsOwnWorkspace` measures the same
with the install in the temp folder, `realpath` in its own workspace included. `main`'s fence keeps
`SandboxHiddenRoots.current()` alone, a run `shell.sandbox` confines `confined()`.

**A shell whose workspace a link leads to a folder hidden from it, or to another agent's workspace, is refused (JF-1544,
JF-1569).** Before it makes the command's output file, `ShellExecTool` asks `HarnessSandbox.refuseLinkedWorkspace`, which
compares the workspace as `WorkspaceFiles.workspacePathAsNamed` names it, for a copy its root's, with the folder the
command would open. A custom agent's command and the Main Agent's under `shell.sandbox` are refused with
`shell_workspace_linked` where a link there leads into a hidden folder, a `DENY_READ_HOME` secret or another agent's
workspace, or to a folder that holds one, as the workspaces folder itself does. The message names the link, where it leads
and what to change, and the model gets it as the tool's result under the key too, where a sandbox that cannot start stays an
abort. A command refused for a link that was there when it started leaves nothing in that folder. A workspace written below
a hidden folder works, one in a home folder reached through a link too, and so does a link to an ordinary folder beside the
workspace: a hidden folder that holds both, as the workspaces folder does for a custom agent, already held the workspace as
written.

**JClaw refuses an agent's files where it refuses its shell (JF-1568).** `WorkspaceFiles.workspacePath`, which every reader
and writer of an agent's files goes through, asks `HarnessSandbox.workspaceFilesRejection`, the same judgment,
and throws `WorkspaceRefusedException` with the reason. The Main Agent is judged by the folders a confined run may not open
and by the other agents' workspaces under `shell.sandbox`, and without it by JClaw's secret folders alone, since its shell may
then write in every agent's workspace. `untrusted` counts as on, whoever asks: a guest's download, prompt or queued scrape
job is work outside a tool call, where nothing says for whom it is, so an origin asked there would pass it as the operator's.
A trusted turn's shell still runs there, and may stop what it started. What a caller does with a refusal:

- A tool answers `fs_workspace_linked`, rendered in one place (`ToolRegistry.executeRich`), which also asks for the path of a
  result with files to keep, since the turn saves those as it commits the call. `web_fetch` and `web_scrape` do their work
  without the workspace, so they answer that the page or the crawl was not saved, and why.
- An `/api` route answers 409 `workspace_refused` with the reason (`AuthCheck.workspaceRefused`) and its transaction rolls
  back, so a create or a change of type at such a workspace changes nothing. The agent still lists, and is renamed and
  deleted as any other. An agent's own request to `/api/processes` answers so too, since the commands running there may be
  another agent's.
- A turn runs without what it cannot open: no skills, the approved text of each persona file, no pictures, recordings or
  clips of earlier messages. A file sent on a channel fails as a download does, and the log says why.
- JClaw's upkeep skips that agent with a warning and goes on to the next: the owner's name in `USER.md`, a skill's holders,
  what a deleted conversation saved.
- An MCP server or a developer's approved edit run that has to keep its npx and uvx caches in that workspace, as it does
  while a loosened server's are locked, does not start and says why: another agent's commands could change what it runs
  from there. A server or a run that needs no caches of its own starts.

A caller that opens no file for the agent, or judges the folder itself, takes `followedWorkspacePath`: the shell, a coding
run, and the list and the sweep of background commands, which go over every agent. A cache of what a
workspace holds is asked only after `workspacePath` (`WorkspaceFiles.readIn`) or keeps its answers by the folder it gave
(`SkillLoader.ScanKey`), so nothing read while a workspace was open is given out once it is refused. A workspace that is
no link costs about 10 µs more and no query. A linked one costs 2 to 5 ms and one query each time it is asked for. A turn's
prompt asks twice, once for the persona files and once for the skills: about 0.1 ms, or 6 to 8 ms where it is linked (5 and
50 agents, on a busy Mac).

A path in a workspace that was judged comes from `WorkspaceFiles.acquireInWorkspace`, which refuses one that no longer lies
in the folder judged. The `filesystem` tool, the `documents` tool's append, `skill_read` and `WorkspaceFiles`' reads and
writes of a text (the prompt's, the agent's page's, a saved page's) then open it through `HeldFiles`: every folder on the
way, from the first one JClaw's user could change, is opened by its name in the one above and held, and a link there fails
the call. On a Mac, 15 folders below the home folder, a read of a file costs about 1.2 ms that way in place of 0.02 ms and
a write 0.7 ms in place of 0.06 ms; on Linux 0.08 and 0.04 ms.
`LinkedWorkspaceFilesTest`, `LinkedWorkspaceSwapTest`, `LinkedWorkspaceTurnTest`, `LinkedWorkspaceToolsTest`,
`ApiLinkedWorkspaceTest` and `HeldFilesTest` hold these, with one test each in `ApiProcessesControllerTest`,
`LoosenedServerProgramLockTest` and `JclawEditSpawnTest`.

**A rename and a delete act on the agent's own entry in the workspaces folder (JF-1609)**, its folder or the link there
(`WorkspaceFiles.workspaceEntry`). A link goes alone, wherever it leads, nowhere included. A renamed one leads where it did.
What a deleted one led to stays as it is, the files the agent's own conversations and tasks saved there included, and the
log names that folder. Of the commands running in it, a delete stops all where no other agent works there, and else only
those the agent's own conversations started.

**Another agent's workspace is where that agent works (JF-1569).** The operator ruled on 2026-12-27 that no agent works in
another's through a link, so two agents can no longer share a workspace that way.
`HarnessSandbox.otherAgentsWorkspace` takes the folders from the agents' rows (`WorkspaceFiles.workspacesOfOthers`):
each root agent's, and the Main Agent's with or without a row, at the place its own link leads to if it is one. So two
agents linked to one ordinary folder are both refused, until one of them has a folder of its own. The place counts before
anything is made there, and a folder that holds a link on the way to it, or a folder that link's target passes through
(`Way.steps`), inside the workspaces folder or outside, is refused as one that holds the workspace is, since the workspace
could be replaced there (JF-1567). A link that ends at the workspaces folder or outside it gives its agent no folder. A broken one stops no agent but one whose folder holds a part of
the way: the place that is not made yet, or a link of those that lead round in a circle. A subagent works in its root's
workspace and has none itself. A rename moves the folder and a delete removes it, so the old name is nobody's: a folder
found there is an ordinary one, as it is for a new agent of that name, which takes it with what it holds. Files cannot tell
an agent's folder from an ordinary one, since JClaw writes an agent's Standing Orders into whatever folder its workspace
links to. Folders are compared as the home secrets above are (`isIn`), so another spelling or a second mount of one is that
folder. A shell whose workspace is no link, and a run that no link leads to its folder, cost no lookup. Any other adds one
query and about 25 µs for each other agent (0.4 ms with 5 agents, 1.3 ms with 50, on a busy Mac). Another agent whose
workspace is itself a link costs about 0.3 ms instead, and about 0.4 ms where it links to a second link.

**A command cannot take its workspace's place, nor a confined coding run its folder's.** `file-write*` on a folder covers
that folder's own name, so a macOS profile says apart what stays where it is: for a custom agent `builtInSkillsReadOnly`
(below), and for the Main Agent under `shell.sandbox` and a confined coding run (JF-1567) the folder it may write in and
each folder above it (`withWriteRootInPlace`), pinned as `macProgramLock` pins the folders above a loosened server's files.
The command makes, renames and removes what it likes inside. On Linux the workspace is a mount point, which the kernel
neither renames nor removes. Where the workspace is a link to an ordinary folder, the macOS rules name that folder and those
above it, not the link: the link stays because a command may not write beside its workspace, which it may where the whole
install lies in a shared temp folder. `MainAgentWorkspaceStaysInPlaceTest` tries a move, a removal and an exchange of two
folders in one call, as the Main Agent and as a custom agent on both systems, and holds each to the system's own refusal, so
an attempt that never reached the workspace fails it. Each starts on the workspace's own file system, since a rename between
two fails for any folder: on Linux, where a run's `/tmp` is its own, from the folder that holds the workspace.

`wrapCustomAgentShell` and `wrapKeyConfinedShell` take the workspace with every link on the way to it followed. A link
one of them finds there as it resolves the folder was put there after the check, so it refuses the command wherever that
link leads, nowhere included (`shell_workspace_replaced`, which says to send the command again: the next one is judged
anew). Each resolves the folder once, and the binds, the reopened folder and the built-in skills' rules name that one
path. A test that hands them a folder in macOS's temp folder resolves it first, since that folder lies behind a link.
The check adds well under 1 ms to a command's start where the workspace is no link.
`LinkedWorkspaceShellTest` holds the refusals that start no sandbox on any system, and runs the workspaces that work in
the real sandbox on macOS and Linux.

A custom agent's copies of the built-in skills (`utils.BuiltInSkills`: `skill-creator`, `jclaw-api` and
`task-creator`) are read-only to its shell, as the file tool keeps them (JF-392). On macOS
`customAgentMacosProfile` denies writes and hard links on each folder after the workspace reopen, and the unlink
of `skills/` and of the workspace itself: Seatbelt matches by path, so a rename would carry a folder out from
under its rule. On Linux each that is a folder of the workspace is a read-only bind after the workspace's, with `skills/`
bound onto itself just before them (`HarnessSandbox.pinSkillsFolder`); one behind a link of the agent's own is bound where
it lies in the workspace, and never outside it (`Allowances.withBuiltInSkills`). The kernel renames no mount point, and
without the bind of `skills/`, `mv skills` carried the read-only binds along and left the names free for a folder of the
run's own on its next run (measured in a throwaway container of the published image). Measured on macOS
(`HarnessSandboxTest.macACustomAgentCannotChangeItsBuiltInSkillByAnyRouteTried`) and in that container: a write,
a removal, a new file, moving the folder or `skills/`, and a hard link are refused, and on macOS a case variant,
a symbolic link and moving the whole workspace too, while reading the skill and writing skills of its own still
work. Where an agent has no folder by a built-in's name, Linux binds nothing there, nor `skills/` where it has none of
them, and its shell can make one; it then holds no built-in copy, and the file tool still refuses the name. A Linux
command starts only where each of its binds, that of `skills/` too, stands at its path and leads where JClaw's own path
does (`LockedMountCheck`, below; JF-1491).

**The Main Agent's shell is fenced from JClaw's own files (JF-325).** While `shell.sandbox` does not
confine it, `main`'s `exec` and its copies run through `HarnessSandbox.wrapMainFence` (`Confinement.FENCE`):
everything stays as it was except `HarnessSandbox.MainFence` and, on Linux, the folders of the services that run as
JClaw's own user (below). The secret folders (`SandboxHiddenRoots.closedToMainAgent()`) can be neither read nor written.
`logs/` is read-only (`MainFence.mainAgent`, JF-1767), so the agent can look into a failed start, restart or upgrade.
The backup folder is read-only, because the operator's backup task uploads it: reopened inside a secret folder, and an entry
of `MainFence.readOnly` elsewhere, which keeps it in place too (JF-1611, below). The program files (`Play.applicationPath`,
`Play.frameworkPath` and `~/.gradle`, which a restart loads its jars from) are read-only, with the workspace root
writable again inside them. It fails closed like a custom agent's run, and honours `setCustomAgentOverrideForTest`
the same way. A command that names a skill secret still reaches JClaw's loopback secrets proxy (JF-324).
On macOS the profile ends with JF-697's rules (below), then two more things. macOS starts no setuid program inside a
sandbox (measured on 27.0.1 under a bare `(allow default)`: `ps`, `top`, `sudo`, `crontab`, `su` and `traceroute` fail
with EPERM), so `/bin/ps` and `/usr/bin/top` run outside it (`with no-sandbox`); the others stay unavailable to the
fenced shell.
And JClaw's own attach socket, `.java_pid<JClaw's pid>`, takes no connection, rename or link, so `jcmd` cannot read
from JClaw's memory what the fence hides on disk; any other JVM still attaches
(`SandboxJvmAttachTest.theMainAgentsFencedShellCannotAttachToJclawsOwnJvm`). Another process's environment is not a
route on macOS 27: `ps -E` prints none for a same-user process (measured).
`ShellExecSandboxTest` pins both platform forms and probes the real one on the host.

What the Main Agent may read of JClaw's own folders, each looked at for JF-1767 (the operator's ruling of 2026-12-30:
read-only where it is safe, never `certs/` or `data/`). It changes none of them, and its file tool follows the same list:

| Folder | Main Agent | Why |
|---|---|---|
| `conf/`, the program files, `docs/`, `skills/` | reads | No secret is in them. |
| The backup folder | reads | The operator's backup task uploads it (JF-325). |
| `logs/` | reads | What it is asked to explain is there, and `EventLogger` masks credentials. Lines from before the mask (2026-10-13) go with Log4j's 30-day archives. |
| `certs/` | closed | The key every stored credential is encrypted under. |
| `data/`: the database, `credential-encryption.json`, `whatsapp-cobalt/`, `skill-kept/` | closed | Credentials and channel sessions. |
| `data/heap-dumps/` | closed | A memory dump holds every key and password JClaw had decrypted. The launch options write it here, never to `logs/`, and a start moves one an earlier release left there. |
| `data/`: `jclaw-lucene/`, `voice-refs/`, `graph-eval/` | closed | The text of every chat, people's voices, and the held-out answers of an eval. |
| `data/`: the model folders, `playwright-driver/`, the status files | closed | Nothing secret is in them, but nothing the agent was found to need either, so `data/` stays one rule. |
| `.skill-staging/`, `.mcp-runner-files/` in the workspace root | closed | Credentials an update carries over, and an MCP server's own files. |

`data/` is hidden whole, so a folder added to it later starts closed. The other fences keep `logs/` hidden: a stdio MCP
server runs other people's code, a custom agent's customers may steer it, and a coding run was ruled out on JF-339. A
guest's turn of main reaches neither route: it is offered no file tool, and its shell call is refused
([trust](trust.md)). A `logs/` that is a link into a closed folder, or to a folder commands write, stays hidden.

On Linux (JF-345) the fence shares `/tmp`, where HotSpot binds the socket whatever `java.io.tmpdir` says, and the PID
namespace, which keeps `ps` and an attach to any other JVM, though Landlock's signal scope (JF-793, below) takes
`kill` and an attach to a JVM whose listener is off where the kernel has it. So `mainFenceLinuxArgv` binds `/dev/null`
over `/tmp/.java_pid<JClaw's pid>`, after every other mount so no bind of a folder above it brings the socket back, and
runs the command in a user namespace of its own whoever starts bwrap. At that name `jcmd` finds no socket ("is not
secure: file is expected to be a socket"), a connection is refused, and `rm` and `mv` fail with "Device or resource
busy" and `ln` with "Invalid cross-device link". The user namespace closes the other way to the host's `/tmp`,
`/proc/<pid>/root` and `/proc/<pid>/cwd` of any process outside, which the kernel refuses across one, and with it
`/proc/<pid>/environ`, where JClaw's environment holds what `certs/.env` set. A bwrap that is not setuid always made
one; a setuid bwrap made none, and with the bind alone `jcmd` attached through `/proc/<pid>/root/tmp`
(`SandboxJvmAttachTest.onLinuxTheMainAgentsFencedShellFindsJclawsOwnSocketAtNoPath`,
`ShellExecSandboxTest.onLinuxTheMainAgentsFencedShellCannotReadJclawsEnvironment`). JDK 25's `jcmd` falls back to `/tmp`
when `/proc/<pid>/root` is refused, so another JVM still attaches if it shares the host's `/tmp`; one with a `/tmp` of
its own, in a container or a service with a private `/tmp`, is out of reach: `jcmd` fails after 10.5 s ("Unable to open
socket file"), and the JVM prints a thread dump at each SIGQUIT it sends (measured in the dev image, six in one run).
The bind needs the socket in place: over a missing path bwrap leaves an empty file in the host's `/tmp`, which the
operator's `jcmd` refuses, and which the JVM's rename replaces when it starts listening, in front of a fenced command
still running. So `services.OwnAttachListener.own()` starts JClaw's listener first, as `jcmd` does (a trigger file in
`/tmp`, then SIGQUIT), and the fence fails closed when none answers within 10 s. Its probe, a non-blocking connect that
sends nothing, removes what is at the socket's path only when the connection is refused, so a socket left behind or a
file gives way. HotSpot serves one client at a time with a backlog of 5, and while the operator's `jcmd GC.heap_dump` or
a profiler holds the listener the kernel turns a probe away with EAGAIN once 6 wait: removing the socket then would
detach every running fence's bind from it and put the listener JClaw starts next in their reach
(`OwnAttachListenerTest.aListenerWithAFullQueueKeepsItsSocketAndGetsNoSignal`). A socket that neither takes nor refuses
the connection counts as listening; a path it cannot probe otherwise, such as a socket JClaw may not write to, refuses
the run (`ShellExecSandboxTest.onLinuxTheFenceStartsNothingWhenJclawsOwnSocketCannotBeProbed`). Under
`-XX:+DisableAttachMechanism` no listener can start, so nothing is bound; under `-Xrs`, where SIGQUIT would end the JVM,
none is sent, and HotSpot has started its listener at boot, so the fence covers that one. Since the fence always asks
for a user namespace, `HarnessSandbox.mainFenceProbe` launches one before its first run: a setuid bwrap on a host with
user namespaces turned off passes the readiness probe, and every fenced command would otherwise fail inside bwrap rather
than be refused naming the cause (measured in the dev image under a setuid bwrap, with a seccomp profile that refuses
new user namespaces standing in for such a host: the readiness probe passed, the fence probe failed, and
`ShellExecSandboxTest`'s fenced runs were refused with "'bwrap' cannot start the Main Agent's user namespace";
`ShellExecSandboxTest.onLinuxTheFenceStartsNothingWhereBwrapCannotStartItsUserNamespace` takes that refusal through
`HarnessSandbox.callWithMainFenceProbeForTest`). The trust folder stays a read-only bind, since `/tmp` is not replaced.
Measured in the dev image (bubblewrap 0.11.1), as uid 1000 with bwrap as installed and setuid and as root, with those
tests, `OwnAttachListenerTest` and `McpServerFenceTest`; the build host runs the run tests too.

Removing the socket from outside detaches that bind, and a fenced command still running then wrote
`/tmp/.attach_pid<pid>`, sent SIGQUIT, on which HotSpot binds a new socket, and attached (measured in the dev image). So
two narrow fixes keep the socket in place and its listener from restarting (JF-686, the operator's ruling of
2026-12-05). `jobs.OwnAttachSocketFreshnessJob` sets the socket's access and modification times every hour
(`OwnAttachListener.keepFresh`): systemd-tmpfiles, which ages `/tmp` by them, 10 days on Fedora and Ubuntu, takes the
socket for a dead one, since its live-socket check reads `/proc/net/unix`, where the socket keeps the
`.java_pid<pid>.tmp` name HotSpot bound before its rename (measured with systemd-tmpfiles 259 at a 2 s age: the socket
was removed, and once refreshed it was kept and `jcmd` still attached). And bwrap loads a seccomp program
(`tools.MainFenceSignalFilter`) that refuses with EPERM a SIGQUIT sent by `kill`, `tgkill`, `rt_sigqueueinfo` or
`rt_tgsigqueueinfo` to JClaw's pid, its process group, the caller's group (JClaw's: nothing starts the fence in a
session of its own) or every process, and whatever the target by `tkill`, through a pidfd or as a descriptor's I/O
signal (`F_SETSIG`). `tkill` names one thread, which the program cannot tell from another process's, and HotSpot's VM
Thread, whose id is not the pid, leaves SIGQUIT unblocked for the JVM's whole life: of a plain JVM's 18 threads only it
and the first, whose id is the pid, do. Measured in the dev image (Linux 7.0.14 aarch64, JDK 25.0.5, bubblewrap 0.11.1,
uid 1000; JF-706), with the socket removed outside and the trigger file written: a `tkill` of the VM Thread's id
started the listener and `jcmd` attached, while one of Common-Cleaner's started nothing. Refusing every `tkill` that
carries SIGQUIT (the operator's ruling of 2026-12-07) has musl's `raise()` and `pthread_kill()`, which call `tkill`,
fail with EPERM for a SIGQUIT a fenced program sends itself (inferred from musl's source, not run); glibc's call
`tgkill`.
It refuses every `TIOCSTI`, whatever it types: the character, which a terminal turns into a SIGQUIT for
its foreground group, sits behind a pointer the program cannot read, so a fenced command cannot type into a terminal
at all. It also refuses a fenced command a mount namespace of its own (JF-1572, below). The program covers x86_64 with
its x32 and i386 ABIs and aarch64 with arm's; on any other architecture the fence starts nothing, nor where the
program's file cannot be written, nor where bwrap cannot load it (a kernel without seccomp filters, a container runtime
that refuses a nested one), which a probe loading it finds before any command starts and names. A SIGQUIT to any other
process by `kill`, `tgkill`, `rt_sigqueueinfo` or `rt_tgsigqueueinfo` goes through this program, so that without
Landlock's signal scope (JF-793, below) the fenced command still attaches to every other JVM, which `jcmd` signals by
`kill`. bwrap reads the program only from a descriptor, so `/bin/sh` opens it from `data/main-fence-signals-<pid>.bpf`,
which the fence hides and no other JVM started from the same folder writes, and becomes bwrap by its path. The shell
takes no option: busybox ash, `/bin/sh` on Alpine, refuses `-p` ("illegal option -p", exit 2), and with it every fenced
command and every stdio MCP server would be refused there.

That shell, and a bwrap that is not setuid, run outside every sandbox, so no variable the model sets may change how
they load or start: the model's loader variables (`SubprocessEnv.isLoaderVariable`: every `LD_` and `MALLOC_` name and
the rest glibc 2.43 dropped for a setuid program, measured) and a shell's start variables (those bash's `-p` ignores,
the functions in `BASH_FUNC_*`, and `PS4`) keep JClaw's own values there, and `/usr/bin/env`, inside the fence and just
ahead of the command, sets every one the command's environment holds and unsets JClaw's others
(`HarnessSandbox.withStartVariablesInside`). A library named in `exec`'s `env.LD_PRELOAD`, or in a stdio MCP server's
environment, otherwise ran in the shell with JClaw's reach, under a setuid bwrap too, whose loader drops the variable
for bwrap itself (measured, below), and bash as `/bin/sh` ran a command the model's `PS4` held once its `SHELLOPTS`
turned tracing on, outside the fence (measured). Inside, not with bwrap's `--setenv`: a setuid bwrap's loader drops
the loader variables from its own environment, so a value the command shares with JClaw was lost (measured), and
`--setenv GCONV_PATH` would put the model's value back into the setuid bwrap, whose C library loads code from there
when it converts a character set (inferred). Only those names go on an argv every user on the host can read; the
other variables, a credential's included, go through the environment. A custom agent's `exec` and the Main Agent's under
`shell.sandbox` start bwrap the same way (JF-707, above).
`SandboxJvmAttachTest.onLinuxAFencedCommandCannotSigquitJclawsPidOnceItsSocketIsRemovedOutside` drives the measured
route, a `kill` to JClaw's pid, with an unfenced control,
`SandboxJvmAttachTest.onLinuxAFencedCommandCannotTkillJclawsVmThreadOnceItsSocketIsRemovedOutside` drives a `tkill` to
the VM Thread's id the same way (JF-706),
`ShellExecSandboxTest.onLinuxTheFencedShellCannotSigquitJclawByAnySyscallTheFilterChecks`
makes one syscall for each check, `ShellExecSandboxTest.onLinuxALibraryTheModelPreloadsLoadsOnlyInsideTheFence`,
`onLinuxTheModelsShellOptionsRunNothingOutsideTheFence`, `onLinuxALoaderVariableTheCommandSharesWithJclawReachesItThroughASetuidBwrapToo`,
`onLinuxTheFenceStartsNothingWithoutItsSignalFilter` and
`McpServerFenceTest.onLinuxAFencedServersPreloadedLibraryLoadsOnlyInsideTheFence` drive the environment and each
refusal, and `MainFenceSignalFilterTest` pins the argv and runs the program for every ABI on any host. Green in the
dev image (bubblewrap 0.11.1) as uid 1000 with dash, busybox ash and bash as `/bin/sh`, the last with bwrap setuid, with
those tests, `SandboxJvmAttachTest`, `SandboxSameUserServiceTest`, `HarnessSandboxTest` and `OwnAttachListenerTest`,
except the `tkill` test, which has run there only with dash as `/bin/sh` and bwrap not setuid.
Each refusal's test failed with its check taken out, the preload tests under the setuid bwrap; with `-p`, busybox ash as
`/bin/sh` refused every fenced start, and with a variable passed on only where its value differed from JClaw's, a setuid
bwrap lost the one the command shared with JClaw. On Alpine 3.22 (busybox ash, bubblewrap 0.12.0) the fence's first
steps, run by hand, loaded the program, set and unset the variables inside, and refused a SIGQUIT to the pid the program
names while one to another process went through. The x86_64 tables have not run on a kernel.

Left open, documented by the same ruling (JF-686) and, for the thread ids, the operator's ruling of 2026-12-07 (JF-706):
- On a kernel without Landlock's signal scope (JF-793, below), `kill` and `rt_sigqueueinfo` take the id of any of
  JClaw's threads, which `/proc/<pid>/task` lists, and signal the whole process, while the program knows only the pid,
  and JClaw's threads come and go after it is loaded. Measured as for `tkill` above (JF-706), inside the filtered fence:
  `kill` of the pid was refused, while `kill` and `rt_sigqueueinfo` of another thread's id each started the listener,
  and `jcmd` attached. So there a command that knows this still restarts the listener once the socket is gone. The
  operator's ruling of 2026-12-07 leaves both open: since the freshness job, the route needs the operator's `rm` or a
  cleaner that ages by birth time, a fenced command still waiting then, and that command knowing thread ids. A list of
  JClaw's thread ids taken when a fence starts would miss the threads started after it, and a supervisor checking each
  target's `Tgid` through seccomp user notification needs a process of its own for each command. The signal scope
  refuses both.
- The socket can still go some other way: the operator removes it, or a cleaner ages by birth time alone or by an age
  under an hour. The listener JClaw's next fenced run (`OwnAttachListener.own()`) or the operator's `jcmd` then starts
  is in reach of every fenced command still running, signal or none (inferred from the measured route).
- A command started before JClaw restarts attaches to the new JVM, whose pid its fence never covered. Measured in the
  dev image (JDK 25.0.5, bubblewrap 0.11.1, uid 1000): a command fenced for JVM A was refused by A, kept running after
  `kill -9` of A, found JVM B with `pgrep`, wrote B's trigger file and sent SIGQUIT, and its `jcmd` printed B's VM
  version 88 ms after B was launched, before any of B's own code ran, so nothing JClaw does at boot comes first. On
  macOS (JDK 27.0.1) the same held under the profile's rule written for A's pid. Landlock's signal scope refuses that
  SIGQUIT, but the listener B starts for its own first fenced run is in the command's reach all the same
  (inferred). Only a fence that dies with the JVM that started it would close this, and Main Agent background commands
  outlive a restart by design (JCLAW-1565).

A `/tmp` of the fence's own would close all three, but the fenced command must still attach to every other JVM, and
they listen in the host's `/tmp`; a PID namespace of its own is declined for the same reason and for `ps`,
and would not stop JClaw restarting the listener itself. A bind over `.java_pid<pid>.tmp`, where HotSpot binds before
its rename, would do nothing: HotSpot unlinks that path first, which detaches the bind (measured: inside such a fence
the path was gone once the listener started).

**Nor can a fenced command have a service that runs as JClaw's own user start a process outside the fence (JF-684).**
Such a service runs what a client asks with none of the fence's limits, so through it a command read JClaw's hidden
folders, and could attach to JClaw (inferred). Measured in a throwaway container of the dev image with systemd as its init and the
user's manager lingering, as uid 1000: `systemd-run --user --wait --pipe cat <file in data/>`, and `tmux run-shell`
against a server started outside, printed the file through the fence, and `screen -X screen` had a session started
outside write it out; as root, `systemd-run` had the system's manager do the same. So `mainFenceLinuxArgv`, after its
root bind and what the lock binds outside the workspaces, empties the folders those services listen in
(`HarnessSandbox.mainFenceServiceMounts`): `/run/user`,
systemd-logind's per-user folders, which hold the user's manager, the session bus and, by the XDG spec, every other
per-user service's sockets, with an empty private `/run/user/<uid>` of the command's own for `XDG_RUNTIME_DIR`;
screen's `/run/screen`, writable by all, since a screen with no setuid or setgid bit, as it is behind the fence,
refuses it otherwise; and tmux's `/tmp/tmux-<uid>`, private, as tmux needs it. JClaw makes tmux's folder first where it
is missing: bwrap would make it readable to all in the host's `/tmp`, where tmux then refuses it (measured), and a
server the operator started while a command ran would listen where the fence's mount is not. As root every service
under `/run` runs as JClaw's user, the system's systemd and Docker included, so the fence then gets the runtime folders
of its own a custom agent's run gets (`linuxOwnRuntime`). The tmpfs goes over `/run/user`, not the user's folder in
it: with shared mount propagation, a login while a fenced command ran mounted the user's new folder in the command's
namespace too, beneath that tmpfs, where the command does not see it; in a fence without the tmpfs it saw the new
manager's socket (both measured). A tmux or screen server the command starts serves it within the command and is out of
reach of its next one, and nothing of the operator's in the user's runtime folder is in reach: `systemctl --user`,
the session bus, `gpg-agent`'s and a rootless Podman's sockets, nor for a stdio MCP server that needs one, unless the
operator sets its `runUnfenced`. `SandboxSameUserServiceTest` probes each route with an unfenced control, the
command's own tmux and runtime folder, and that the network, the home folder and `ps` stay;
`ShellExecSandboxTest.theMainAgentsFenceEmptiesTheFoldersOfTheServicesRunningAsJclawsUser` pins the mounts. Green in
that container with `ShellExecSandboxTest`, `McpServerFenceTest`, `SandboxJvmAttachTest`, `SandboxSignalTest` and
`SandboxLocalServiceTest`, as uid 1000 and as root, and as uid 1000 with `HarnessSandboxTest` and
`OwnAttachListenerTest`; the build host runs the run tests too. The modes need `--perms`, which bubblewrap 0.5.0 added;
it also ran on 0.6.1 (Ubuntu 22.04) and 0.6.3 (Rocky Linux 9). Rocky Linux, RHEL and AlmaLinux 8 ship 0.4.0, which
refuses it ("bwrap: Unknown option --perms", measured on Rocky 8), so `HarnessSandbox.mainFenceTakesPerms` launches
the fence's probe with `--perms` first (`mainFencePermsProbe`), and where only the one without it starts, the same
folders are emptied with no mode: bwrap makes each 755 (measured on 0.4.0), the services outside stay out of reach, the
command's own tmux and screen refuse their folder, and JClaw logs that once
(`SandboxSameUserServiceTest.onLinuxABwrapWithoutPermsStillEmptiesTheServicesFolders`, through
`callWithMainFenceProbeForTest`). Refusing such a bwrap instead would refuse every Main Agent command and stdio MCP
server there, though everything else in the fence runs on it. The folders are found by JClaw's uid, so where `UnixSystem` cannot read it
the fence starts nothing (`existingServiceFolders`).

**Nor can a fenced command use an X display whose server checks the cookie (JF-701); one that admits the user by
uid, as the stock X sessions of Debian, Ubuntu and Fedora do, is closed by Landlock alone, where the kernel has it
(JF-793, below).** An X server that runs as the user,
Xorg without root or Xwayland, lets any client it admits type into the operator's terminal, which runs what is typed
outside the fence. Measured in the dev image (Ubuntu 26.04, bubblewrap 0.11.1, Linux 7.0.14) with Xvfb and an xterm started
outside, as uid 1000 and as root: a fenced `xdotool … type 'cat <file in data/> > <out>'` had the xterm write the file
out. Such a server listens at `/tmp/.X11-unix/X<n>`, in the `/tmp` the fence keeps, and on the abstract socket
`@/tmp/.X11-unix/X<n>`, which only a network namespace bounds, and the fence shares the host's. Hidden alone, the folder
left the abstract socket, through which the fenced client still reached the server; hidden alone, the cookie left the
path socket, where the server refused the client as it did on the abstract one (both measured by hand). So, by
the operator's ruling (comment 17541), `mainFenceServiceMounts` empties `/tmp/.X11-unix` too, writable by all as on
the host, so a command's own Xvfb still listens there (measured), and `mainFenceLinuxArgv` puts `/dev/null` over the
cookie files, last beside the attach socket (`HarnessSandbox.displayCookies`): the files JClaw's `XAUTHORITY` and
`ICEAUTHORITY` name, `.Xauthority` and `.ICEauthority` in JClaw's `HOME` and in the user's home, and the files the
running session names (`sessionCookieNames`, JF-782), each at its real path, where it is a regular file and not
beneath a folder the fence already empties. The folder is never made where it is missing, since an X server wants it
root's. A Wayland compositor's socket is under `/run/user`, so hidden with it (inferred). The cost the operator
accepted: the Main Agent's commands, and every stdio MCP server, open no window on a display that checks the cookie; a
server that must sets `runUnfenced`. `SandboxSameUserServiceTest.onLinuxAnXServerThatChecksNoCookieRunsNothingForAFencedCommand`
(a server at its path alone, with `-ac`) and `onLinuxTheXDisplayRunsNothingForAFencedCommandWithoutItsCookie` (at its
path and on its abstract socket, with a cookie the fence takes for JClaw's through `callWithDisplayEnvironmentForTest`)
drive the route, each with an unfenced control that has the xterm write the hidden file out, and each failed with its
own mount taken out; `ShellExecSandboxTest` pins the mounts and their order. They skip where Xvfb, xterm or xdotool is
missing; the build host has all three. `onLinuxTheFenceHidesTheCookiesJclawsEnvironmentAndTheUsersHomeName` pins that the
fence takes the cookie's names from JClaw's own `XAUTHORITY` and `HOME` and from the user's home in the password
database, which it covers even where JClaw's environment sets neither, as for JClaw started by a service.

**Nor can it read a cookie file only the running session names, nor have the X session manager run a command for it
(JF-782).** JClaw started as a service shares no variable with the desktop session, and display managers keep the
session's cookie away from `~/.Xauthority`. Measured in the dev image as uid 1000 with an Xvfb and an xterm outside, the
cookie at each place named only by the server's `-auth` or the xterm's `XAUTHORITY`, JClaw's environment naming none,
and an unfenced control that had the xterm write the hidden file out every time: before the fix a fenced `xdotool`
reached the display with SDDM's `/tmp/xauth_*` (sddm 0.21's tmpfiles.d in Ubuntu 26.04 names them "xauth files passed
to user sessions"), LightDM's `/run/lightdm/<user>/xauthority` (its `user-authority-in-system-dir`), `xvfb-run`'s
`/tmp/xvfb-run.*/Xauthority` and a `startx`-style `/tmp/serverauth.*` that only the server's `-auth` names; it was
refused with GDM's `$XDG_RUNTIME_DIR/gdm/Xauthority`, mutter's `.mutter-Xwaylandauth.*` and KWin's `xauth_*` there,
beneath the `/run/user` the fence empties. Through XSMP a client that the session manager admits registers its
`RestartCommand` with `SmRestartImmediately`, which the manager runs outside the fence once the client goes: xsm,
started outside with its `ICEAUTHORITY` in `/tmp` and standing in for gnome-session and ksmserver (not run), ran a
fenced client's `cat` of the hidden file, the client reaching it at `/tmp/.ICE-unix/<pid>` with the cookie read from
that file. So `sessionCookieNames` reads `/proc` at each fenced start, the `XAUTHORITY` and `ICEAUTHORITY` of each
process that may choose what every later fence covers, and the file after each `-auth` on its argv, whatever the
program's name, and `displayCookies` covers each that is an absolute path to a file JClaw's uid owns, with JClaw's own.
A list of X servers' names would miss a server it does not hold, a distribution's wrapper or another VNC or nested
server, and leave that display's cookie readable; a tool whose `-auth` names a file of its own, such as a token, has
every fenced command see that file empty, a fault that shows and leaks nothing (comment 18308). A process may choose
only where it is in JClaw's user namespace, which no fenced command is; its real, effective, saved and filesystem uid
are all JClaw's, and it started with no privileges its starter lacked
(AT_SECURE in its `auxv`, read as wide as its program's words, which its ELF class gives, since a 32-bit program's
pairs are 32 bits wide on a 64-bit kernel); and it is neither a bwrap nor the shell `withSignalFilter` starts bwrap
through, matched by its exact script. A process that names a file not yet taken has its files read again between two
reads of its start time in `stat`, and names nothing unless the two agree: a pid freed while the scan reads it can pass
to a fenced command's process, which runs as JClaw's uid with AT_SECURE clear (inferred, from the review of the
branch). Measured in the dev image: as uid 1000, `readlink` of a root process's `ns/user` gives nothing while its
`cmdline` reads, so a JClaw not run as root reads no other uid's process; as root, su, sudo-rs and sudo.ws at their
password prompts, run by uid 1000, held real uid 1000 and the other three 0, with the caller's `XAUTHORITY` and argv and
AT_SECURE set, so the uid filter keeps another user's names out of a root JClaw's fence. The bwrap JClaw starts for
each fenced command and stdio MCP server stays outside the sandbox, in JClaw's namespace as JClaw's uid, with the
command's own environment, the model's `env` included, and the server's arguments on its argv, and the shell JClaw
starts it through holds the same until it becomes bwrap. Before those two were left out, a fence started while a
fenced command ran covered the file that command's `XAUTHORITY` named (measured with a foreground `exec`) and the one
after `-auth` on its argv (measured), so a stdio MCP server the Main Agent adds, for as long as it runs, or a custom
agent's confined command could choose a file the Main Agent's commands and servers started meanwhile would see as
empty, or, swapping it for a folder, have bwrap refuse to start them (bwrap refused a folder there, measured). A
background `exec` named nothing once started: its processes ran in the sandbox's namespace and its bwrap had exited
(measured). A bwrap is left out wherever its parent is, since one outlives a JClaw that stops without killing it.
Every other process JClaw starts outside the fence still counts: it can change the files it names itself, so naming one
gains it nothing, and only those two carry the model's `env` and a server's arguments outside the sandbox. A scan that
left out every process JClaw started dropped the cookie of an Xvfb that `xvfb-run`, run as JClaw's child, started, as a
stdio MCP server run without the fence starts one for a browser that shows its window: a fenced `xdotool` then typed
into an xterm on that display (measured in the dev image as uid 1000; the xterm stood in for the browser).
A covered cookie stays covered only while it keeps its name: a fenced `exec` renamed `xvfb-run`'s folder, which the
user owns in `/tmp`, and so took the cookie away from the name the server's `-auth` and its command's `XAUTHORITY`
give the next fence, which then found no file there and covered nothing (measured in the dev image as uid 1000; the
review that found it read the moved cookie from a bwrap with the fence's mounts). So `mainFenceLinuxArgv` binds over
itself each folder above a cookie that a command of JClaw's uid could rename, one whose parent it may write to or
owns and so could make writable (`renamableFolders`), outermost first, right after the root bind and before anything
is mounted beneath it, with `--dev-bind-try` so that the folder keeps its devices and one its owner removed in the
meantime is skipped. One that also holds a folder of the fence's own is kept in place at a lower cost (JF-1572, below).
A folder inside the workspace is bound again after the workspace's bind, which comes from the host
and would undo it; one beneath a read-only bind needs nothing, since nothing there can be renamed. The kernel refuses
to rename a mount point, and the same fenced rename then failed with EBUSY (measured). No other folder is bound, since
each bound folder is a mount of its own and the kernel moves and links no file from one mount to another, even on one
filesystem: with every folder above a cookie bound, `/tmp` among them for a cookie in a folder of its own there, a
fenced move from `/tmp` to `/var/tmp` failed with EXDEV (measured), as one from `/tmp` into the home folder would for
`~/.Xauthority` (inferred). As root every folder can be written to, so every folder above a cookie is kept in place;
`/tmp` is not bound then, since the fence empties tmux's folder in it.
The cost as a user: a fenced command cannot rename or remove a bound folder,
such as `xvfb-run`'s while that runs, nor move a file into or out of it other than by copying. A fence with such a
folder starts its command behind `LockedMountCheck` (below; JF-1491). One without starts as before: the other folders it
binds from the host are JClaw's own and those above them, mount points in every fence.
A process naming nothing the scan has not already taken is not checked further. In the dev image (arm64, Docker on a
Mac, beside other test runs), two runs of the code before the start-time check and two after, back to back: with 307
processes the scan took 2.4 to 2.5 ms at the median both before and after, and with 100 more each naming a file of its
own 4.0 to 4.4 ms before and 5.8 to 5.9 ms after; a fenced `sh -c true` through `ShellExecTool` took 7.4 to 10.5 ms at
the median of 20, with or without a cookie four folders down in `/tmp`, a spread the change did not move. xsm refused
the fenced client on its path socket once the cookie was hidden, so `/tmp/.ICE-unix` stays as it is: emptying it
would close nothing more there. GNOME keeps ICE's cookie in `/run/user/<uid>`, hidden with it (inferred).
`SandboxSameUserServiceTest.onLinuxTheXDisplayRunsNothingForAFencedCommandWhoseCookieOnlyItsServerNames`,
`onLinuxTheXDisplayRunsNothingForAFencedCommandWhoseCookieOnlyTheSessionNames` and
`onLinuxASessionManagerStartedOutsideRunsNothingForAFencedCommand` (python3 calling libSM) drive the three routes, each
with its unfenced control and the program naming the cookie started apart from the test's JVM, as a session's is; they
failed first on a skeleton that kept the old behaviour, and skip where Xvfb, xterm, xdotool, xsm or libSM is missing.
`onLinuxAFencedCommandNamesNoCookieForALaterFenceWhileAnXServerOutsideDoes` starts a fenced command naming a cookie
both ways, one still JClaw's child and one whose parent has gone, beside a process running as an X server that JClaw
started and a session's, each naming its own; it failed on the scan that left out JClaw's descendants, which dropped
the X server JClaw started, and its earlier form, without that server, on the scan that took every process in JClaw's
namespace. `onLinuxTheXDisplayOfAnXvfbRunJclawStartedRunsNothingForAFencedCommand`
drives the `xvfb-run` route above with its unfenced control, and failed on the scan that left out JClaw's descendants.
`onLinuxAFencedCommandCannotMoveTheFolderOfACookieTheFenceHides` has a fenced `exec` rename that `xvfb-run`'s folder
and the next one type into its xterm, each with its unfenced control; it failed first on the fence without the folder
binds, where the rename worked, and
`ShellExecSandboxTest.theMainAgentsLinuxArgvBindsEachRenamableFolderOverItselfBeforeAnythingIsMountedBeneathIt` pins
where those binds go. `theFenceBindsOverItselfOnlyTheFoldersACommandCouldRename` pins which folders are bound, and
`onLinuxAFencedCommandStillMovesAFileOutOfTmpBesideACookieTheFenceHides` drives the move from `/tmp` beside a hidden
cookie with its unfenced control; it failed with every folder above the cookie bound.
`theSessionNamesTheXServersAuthFileAndItsProcessesCookieVariables`,
`aSandboxsBwrapAndItsShellNameNoCookieWhileAnXServerJclawStartedDoes`,
`anXServerUnderAnyNameNamesItsCookieByItsAuthArgument`,
`aProcessNamesACookieOnlyWhereItRunsAsJclawsUidAloneAndStartedWithoutPrivileges`,
`aProcessNamesACookieOnlyWhereItsStartTimeHoldsWhileItIsRead`, `theAuxvIsReadAsWideAsTheProgramsWords` and
`aNamedFileCountsOnlyWhereJclawsUidOwnsIt` pin the scan on a `proc` of their own. Each of its filters, the `-auth`
scan, the variables' scan, `ICEAUTHORITY`, the namespace, each of the four uids, AT_SECURE, the `auxv`'s width, the
start time, bwrap, the fence's shell and the file's owner, failed a test when taken out, as did each clause of
`renamableFolders` and its order.

**On Linux, a folder of JClaw's that a sandbox hides stays at the path it is hidden by (JF-1572, JF-1610).** The mounts that
hide such a folder, or keep it unchanged, name it by its path, so no folder above it may move. In the Main Agent's fence, a
stdio MCP server's and a coding run's, `mainFenceLinuxArgv` keeps in place every folder above a hidden one, a read-only one, the
workspaces, a service's folder it empties or the attach socket it covers that a command of JClaw's uid could rename
(`foldersKeptInPlace`): as an ordinary user the folders of JClaw's own path, as root every one below `/`, so `/tmp` too.
`mv`, `renameat2` with `RENAME_EXCHANGE`, `rmdir`, and a rename through `/proc/self/root` or an open descriptor fail with
EBUSY (measured, Linux 7.0). The workspaces folder is a mount point of its own.

A confined run writes one folder on the host, itself a mount point, so only what lies in that one can move. The checkout an
approved edit works in always holds hidden folders, and the Main Agent's workspace holds one where the operator keeps the
backup folder or the kept skill files there. In both, each folder between the two stays in place in the same way, by mounts
that go in through `linuxArgv`'s `pins` (`HarnessSandbox.keepFoldersAboveHiddenOnes`). No other run writes such a folder: a
confined coding run and a script are refused it (JF-1574, above; `scriptFolderRejection`), and a custom agent's workspace
that holds a hidden folder is not bound back (`SandboxHiddenRoots.beneath`), nor is its `skills/`, so the command changes
nothing in it on the host.

The kernel renames no folder that something is mounted on anywhere in the command's mount namespace, by whichever path. So
the fence mounts the folder's parent a second time inside a folder it covers below it, an empty tmpfs over the folder
there, and another tmpfs over that whole view, before its own mount (`HarnessSandbox.keptInPlace`). A folder bound over
itself, as those above a cookie are, stays in place as well, but is a mount of its own. Measured in the dev image (arm64,
bubblewrap 0.11.1), as uid 1000 and as root, with two folders kept as uid 1000 and three as root, medians of 300 starts in
each of three rounds, on a start of 3.6 to 8.6 ms:

| | Second view | Bound over itself |
|---|---|---|
| Start of a fenced command | 0.2 to 0.8 ms later | 2.6 to 5.2 ms later, with `LockedMountCheck` |
| A 1 GB file moved from the folder to the one above it | renamed, under 0.1 s | copied, 1.1 to 6.4 s |
| A hard link between the two | made | EXDEV |

For the approved edit and the Main Agent's confined shell, with two folders kept and the filter below, a start took 0.7 to
1.8 ms longer. The start itself took 5.6 to 10.1 ms, more with the host's load than with the user. Each figure is the median
of 150 starts of `/bin/sh -c true` by the arguments JClaw builds, with and without in turn, in two rounds as uid 1000 and two
as root. Two moves of a 256 MB file between a kept folder and the one above and a hard link took 3.9 to 7.6 ms with and 4.2
to 7.3 ms without, and the file kept its inode.

A mount needs the folder it covers, so a sandbox leaves out one that is missing. One JClaw cannot look at, or cannot make,
is not taken for missing: `HarnessSandbox.linuxHiddenRoots`, and `present` for what a fence keeps read-only, refuse the start
(`OwnFolderException`) where a folder above is one JClaw's user may change, as every command runs as that user. The refusal
names what the operator has to change (`whatToChange`): a closed folder to open (`chmod u+rwx`), or the link that leads
nowhere or the file in the folder's way, where opening a folder would change nothing.

A command a page steers can bring this refusal on, by closing a folder above one that every sandbox covers, such as the
backup folder. From then on no agent's command and no stdio MCP server starts, and only the operator ends that, with
`chmod u+rwx` on the folder the refusal names: no agent can, as no command starts.

Where each folder above is another user's, as with a disk that is away, no command gets further than JClaw does, so the
folder is left out as before, one of JClaw's own with a warning: a backup disk that is off stops no command (the agent's
decision of 2026-12-28, delegated by the operator). That does not hold where JClaw starts with the disk away and the path
goes through a link in a folder of its user's: the link leads nowhere, so JClaw has only the link to go by, and refuses.
`OwnFolders.isThere` tells a missing folder from one JClaw cannot look at. What to keep in place is decided by the path
alone, as for a confined run, or by one look (`mayWrite`), as the folders may change while JClaw looks.

The mounts keep the folder in place and leave moves and links alone on bubblewrap 0.4.0 (Rocky Linux 8) and 0.12.0
(Debian 13) too. The cost is that no command behind a fence can move the folder the operator keeps JClaw in, nor one above
it. The operator still can, while such a command runs too. Comparing each folder's device and inode with those JClaw
started with was turned down: it does nothing about a command still running, and refuses every command after a move the
operator made until JClaw restarts.

**JClaw follows a link to a folder of its own once, at its start (JF-1611).** A mount holds the folder a link leads to and
never the link. So `utils.OwnFolders` keeps the folder it found behind each path JClaw's own folders and the shared skills are
named by, and JClaw and every sandbox it builds use that one for as long as it is there. `OwnFoldersJob` follows them all
before any channel or MCP server starts; a path set since, such as the backup folder in Settings, is followed when first read.
Where no link is on the way, the path stays as it is written. The link is followed again only once the folder it led to is
gone and it leads to another, as after an operator moved the folder and set the link anew: no command can move or remove a
folder its sandbox covers (above), and one JClaw cannot look at is not gone. A confined command that replaces such a link in
the folder it writes changes nothing for the next one either (`ConfinedFoldersInPlaceTest`). Read such a folder through its
accessor (`WorkspaceFiles.workspaceRoot`, `DatabaseService.backupsDir`, `KeptSkillFiles.root`,
`SkillLoader.globalSkillsPath`) or `OwnFolders.real`, and give a new one an `…AsNamed` twin listed in
`OwnFolders.allAsNamed`, or JClaw and its fence can use different folders.

`Play.applicationPath` is the real folder too: `jclaw.sh` starts a bundle by it, and Gradle starts a checkout by it. The name
the operator started a bundle by goes to the JVM in `-Djclaw.install.path`, and to the `jclaw.sh` the JVM calls for a restart
in `JCLAW_INSTALL_PATH`. With it the macOS rules keep that link in place, the `jclaw` command keeps the name, and
`kill_orphan_jvms` finds the JVM by it after the operator points the link at another install.

The backup folder opens no other secret folder. One that is or holds such a folder, or is named by a path outside them all
that leads into one, takes nothing off the hidden list (`SandboxHiddenRoots.backupsNamedInASecretFolder`). So a backup folder
the operator names by a link elsewhere that leads into `data/` is hidden from the Main Agent; name it by its path in `data/`
to have it read. A backup folder in the workspaces, or one that holds the home folder, the temp folder or a folder the fence
covers, stays writable, since read-only it would stop other work (the agent's decision of 2026-12-28, delegated by the
operator).

A new start follows every link anew, so JClaw asks for none while one leads elsewhere than it did: a restart, an upgrade and
the database maintenance that restarts are refused with the link, both folders and what to do (`OwnFolders.changedLink`).
The link is looked at again right before the hand-over, after the turn that wanted the restart or the look for the latest
release. An operator who changed the link runs `jclaw.sh restart` in a terminal. That start follows the link and asks
nothing: JClaw writes down nowhere where a link led, since a link the operator points at another folder before a start is
the usual way to switch, and a start that waits for an answer would leave JClaw down after a reboot (the agent's decision of
2026-12-28, delegated by the operator). Refusing each command once a link has changed was turned down: it would stop all of
an operator's commands for a change of their own. So was holding the link in place, which on Linux takes a mount on its
whole parent folder (the agent's decision of 2026-12-28, delegated by the operator).

A hidden folder that was there at the start and is gone stops no command either: an operator may have removed it, and nothing
is left there to hide. On Linux JClaw makes its own secret folders again before the command starts
(`HarnessSandbox.ownSecretFolders`), since a mount needs the folder there. On both systems a folder is hidden again once it
is back. `LinkedOwnFoldersTest` runs the three fences in the real sandbox with every folder behind a link. Building a fence
took as long as before: medians of 0.7 to 3.0 ms with the change and 1.3 to 2.4 ms without, 300 a round, in the dev image on
a busy VM.

**JClaw's own Java, and what an upgrade unpacks and keeps, is inside the install (JF-1641).** The fences keep the install
read-only, and that covers what a start or an upgrade puts in it later, for a command that runs on across it too. So
everything JClaw runs, or will run, goes there: its Java in `jre/`, the one it replaced in `jre.previous/`, a download in
`data/jre.staged/`, and in `.jclaw-upgrade/` the new release and the old one until the new one answers. An upgrade leaves the
Java where it is, and `data/`, `certs/`, `logs/` and `workspace/` too (`UPGRADE_STAYS` in `jclaw.sh`), since macOS hides a
folder by its path. A folder added to `SandboxHiddenRoots.secrets` inside the install goes on that list, or
`UpgradeMergeScriptTest` fails. Do not add a folder beside the install that JClaw runs something from: that folder is the
operator's, with projects of theirs in it. `install.sh` downloads and unpacks a new install's Java and bundle in
`.jclaw-install.<pid>/` in the install, never in a temp folder, so both fences keep them read-only from their first byte. A
forced reinstall keeps the install folder itself and replaces what is in it: on Linux the read-only mount of a command that
runs on across it goes with that folder. The files it replaces wait in the work folder, and go back if a step before the
start fails.

`jre_parent` in `jclaw.sh` says where the Java is, and `install.sh` and `install.ps1` look for that function to tell what a
release does. It answers the install unless `.jclaw-java` says `beside`, so no call of `jclaw.sh` takes a Java from beside the
install on its own. Releases up to v1.1.22 kept it there, so the first start of a later one copies it in and writes `inside`
(`bring_jre_in`). It does that once, and only where an earlier release has run (`earlier_release_ran`): not in a bundle
unpacked by hand, nor in a container, whose Java comes with its image. Where the copy fails, as on a full disk, the file says
`beside`, JClaw runs on that Java, and `JavaRuntimeService.besideInstall` keeps it read-only to both fences and to the Main
Agent's file tool until a later start has copied it. The file says `beside` only that long: a start that finds a Java in the
install writes `inside`. Where the file itself cannot be written, the start takes nothing. A JVM that boots also leaves
`data/java-runtime.started` (`OwnFoldersJob`, before any command runs), after which a database is no sign of an earlier
release: that covers a start that could not write the file and one `jclaw.sh` did not make. A source checkout runs on its
developer's Java, and uses none of this. `JavaBesideTheInstallTest` runs commands of both fences across a start and an upgrade
in the real sandbox, and `InstallerJavaScriptTest` across the installer, an upgrade and a forced reinstall.

**Where JClaw runs as root in a container, every fence and the file tool keep the system read-only (JF-1664, JF-1744).**
The operator's decision of 2026-12-30: nothing changes a container, while on a machine of its own JClaw may change the
system and install packages as far as its user can, so `MainFence.keepsSystem` asks `UpgradeService.isContainer`. In the
container JClaw's user owns every system folder, so `MainFence.openAsRoot` reverses the fence: the disk is read-only, and the
folders a command may write are bound back. Those are each folder directly in `/` but the system's (`SYSTEM_FOLDERS`), so
one the operator mounts there stays open, and `/var/tmp`, the home folder and the temp folder where one lies in a system
folder. A list of read-only system folders is not enough: `/bin` and `/lib` are links in `/`, and with `/usr` and `/etc`
read-only a command could still set `/bin` anew (measured in the image). A folder mounted inside a system one, such as
`/opt/media`, is read-only too.
- Each open folder is a mount of its own, so a rename from `/tmp` to the home folder fails with EXDEV, as it does where
  `/tmp` is a file system of its own. `mv` copies instead.
- Never bind a system folder back from the host over the read-only disk, since that opens it. `mainFenceLinuxArgv` leaves
  out each folder above a display's cookie, and each program lock, in the system. The lock itself keeps them, since
  outside a container the system is open.
- A coding run `subagent.acp.sandbox` does not confine reads JClaw's own program in a container and changes nothing in it,
  except in a source checkout, a dev container's, where it works on JClaw's code. Which of the two it is comes from the real
  install folder (`OwnFolders.real`), never a link to it that a command could replace. One whose folder lies where the fence is
  read-only, as an `acp.workdir` in `/opt` does, is refused before the folder is made
  (`HarnessSandbox.refuseFolderTheFenceCloses`), since the harness could write nothing there. A custom agent's shell and a
  confined run have a read-only disk wherever JClaw runs.
- The image keeps root as its user: the folders an existing install mounts belong to root, and handing them over would take
  a step of the operator's.
- A bundle run as root on a machine gets none of this: INSTALL.md advises against it and says what the commands can change.

`RootSystemFoldersTest` pins this, and as root, which takes a container (`docker run --user root` of the dev image), tries
the real folders.

**A fenced command, and a confined one whose folder holds a hidden one, gets no mount namespace of its own (JF-1572,
JF-1610).** A mount of the sandbox holds in the namespace bwrap made. So `MainFenceSignalFilter` refuses with EPERM a `clone`
or `unshare` that asks for a mount namespace and a `setns` to one, or to any namespace whose kind the caller does not name;
`clone3`, whose flags sit behind a pointer the program cannot read, fails with ENOSYS, on which glibc calls `clone`. Those
four are the only calls that change a process's mount namespace (read in the kernel's source): Linux 7.0's `open_tree` can
make one, which a process enters by `setns` alone (measured). A user, PID, network or any other namespace goes through, so
Chromium starts with its own sandbox on (measured, Playwright's Chromium, headless). A fenced start took the same time with
the four checks and without (1.9 to 2.0 ms, medians of 300).

The two confined runs above, an approved edit and the Main Agent's command, load a program of those four checks alone
(`MainFenceSignalFilter.mountNamespacesOnly`, `HarnessSandbox.amongItsMounts`): in a PID namespace of its own such a run
signals no process of JClaw's, and JClaw's pid there may be that of a JVM the run started. Where bwrap cannot load it, or
JClaw has none for the architecture, the run is refused with the reason, as the fence is. Codex's own sandbox starts in a
confined coding run (measured, `codex sandbox`, codex-cli 0.180.0, as uid 1000).

The cost is that a sandbox built on mounts starts neither behind the fence nor in those two runs: `bwrap` and `unshare -m`
fail with "No permissions to create a new namespace" and "Operation not permitted". Codex runs each of its commands under
bubblewrap on Linux, so a coding run behind the fence with `codex exec` can run none, in its default mode or with `-s
workspace-write`, while `codex exec -s danger-full-access` works, limited by JClaw's fence alone, as Claude Code's
`bypassPermissions` is (measured, codex-cli 0.180.0 against a stand-in for its model). The same goes for an approved edit of
JClaw once Linux takes one again (JF-832): `codex sandbox` fails in it with the first of those messages (measured), and the
tests that start JClaw's own sandboxes cannot start them inside it. A list of mount calls to refuse instead would stop
the same tools and leave out what it does not know, and `bwrap --disable-userns` starts nothing in Docker, whose `/proc/sys`
is read-only (measured), and would take Chromium's sandbox too. The view, this refusal and the refusal of the other forms are
the agent's decisions of 2026-12-27, delegated by the operator.
`FenceFoldersInPlaceTest` runs the three fences in the real sandbox, with stand-ins for the install, the framework and the
services' folders, and `MainFenceSignalFilterTest` pins the four calls on every ABI. The rename tests failed first on the
fence without the views, and those on a mount namespace on the filter without the four checks. `ConfinedFoldersInPlaceTest`
does the same for the confined runs, and pins their mounts on every host.

**A process that does not answer the scan holds up no start past 5 s: the start is refused, naming it (JF-826).**
Reading a process's `cmdline` or `environ` takes the lock on its memory map, as `ps` does, and reading its `exe` waits
on the file system its program is on, so a process of JClaw's uid stuck while it holds that lock, such as one faulting
on a network mount that stopped answering, would hold the read until it is unstuck (inferred from the kernel's source,
not measured), and no Java thread can be interrupted out of a read in the kernel. Unbounded, the scan waited on such a
read, and every Main Agent command and stdio MCP server start with it (shown with a stand-in, below). So
`SessionCookieScan` makes every read of the scan on one platform thread and refuses the start once one step of the
scan has waited 5 s, a step being the reads of one process until its `cmdline` names its program, its reads after
that, or the look at one named file's owner; the refusal names the process and, once its `cmdline` is read, its
program, or the file; every start while that read still waits is refused at once and starts no thread, since it would
wait on the same process, and the first start after the process answers scans as before. By the operator's ruling of
2026-12-08 the start is refused rather than made without that process's cookies hidden, which would leave them
readable to the command; the cost is that nothing fenced starts until the process answers. The refusal is a
`HarnessSandbox.FenceHeldUpException`, so its callers say it will pass: the Main Agent's `exec` returns
`shell_fence_held_up`, which tells the model to retry rather than, as `shell_sandbox_unavailable` does, that this
host's sandbox is broken, and `McpServerFence` says the server can start once the process answers, without the advice
to run it without the fence, where it could read the cookie the scan has yet to name. 5 s is about a thousand times a
whole healthy scan (above) and the bound the bwrap probe already has; it bounds each step, not the whole scan, so a
scan of many slow processes goes on while each answers. The hand-off to that thread costs about 55 µs a start: 300
scans of the dev image's `/proc` each way, twice, with other test runs on the host, took 78 to 84 µs at the median
unbounded and 137 to 141 µs bounded, and of an empty `proc` 14 to 15 µs and 68 µs. In `SandboxSameUserServiceTest` a
FIFO no one writes stands in for the stuck read: `aScanWhoseReadOfAProcessWaitsPastTheLimitIsRefusedNamingIt`,
`whileAReadWaitsEveryScanIsRefusedAtOnceAndNoneStartsAnotherReader` and
`onLinuxTheFenceStartsNothingWhileItsReadOfAProcessWaitsPastTheLimit`, which drives `wrapMainFence` and
`wrapMcpServer`, each still waited on it after 5.5 to 6 s with the scan unbounded, on macOS and in the dev image (the
last in the dev image only); the last's checks of the `exec` and `McpServerFence` messages failed while both still
said the sandbox could not start; and `aSlowReadThatAnswersInsideTheLimitStillNamesItsCookie` and
`aScanLongerThanTheLimitGoesOnWhileEachProcessAnswersInsideIt` pin a slow scan that answers.

**Landlock's scopes refuse a fenced command every abstract socket and every process outside, where the kernel has them
(JF-793).** An abstract socket belongs to the network namespace and a signal to the PID namespace, both of which the
fence shares with the host, so no mount reaches either. Linux 6.12 added a Landlock scope for each, and bwrap has no
option for them, so a program of JClaw's inside the fence, ahead of the `/usr/bin/env` step, applies them to itself and
becomes the command (`tools.MainFenceLandlock`). Where the fence binds a folder above a cookie, or a loosened MCP
server's lock binds anything, `LockedMountCheck` (below) runs ahead of it, and it is JClaw's own as well, so nothing of
the command's runs before the scopes hold. The step serves whatever
starts through `HarnessSandbox.wrapFenced`: the Main Agent's `exec`, every stdio MCP server, and a coding run
`subagent.acp.sandbox` does not confine. The runs with a PID namespace of their own (a custom agent's, and any under a
sandbox key) do not use it.
- *What they close.* `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET` refuses (EPERM) a connection to an abstract socket that a
  process outside the command's own domain listens on: an X server's, whoever it admits and whatever cookie the
  command read after its start, a session bus's, and any other service's. `LANDLOCK_SCOPE_SIGNAL` refuses (EPERM) a
  signal to any process outside, one of JClaw's threads by its id included (JF-706). Within the domain both still
  work, and so does the network. Each command gets a domain of its own, so one command signals nothing an earlier one
  left running.
- *The cost the operator accepted (2026-12-07).* A command cannot `kill` a process it did not start, which `exec` with
  `stop` still does for what a command left running, nor `jcmd` a JVM whose attach listener is off, since `jcmd` starts
  it with a SIGQUIT; one whose listener is on still answers. `kill -0` on a process outside fails too, so a script that
  tests a pid file with it takes a running server for a stopped one; `jclaw.sh status` asks who owns `/proc/<pid>` as
  well.
- *Which kernels.* Each scope is asked for alone, never inferred from the version, since RHEL 9.7 reports the Landlock
  ABI that has both (6) and refuses the signal scope. Both: Ubuntu 26.04 and 24.04's HWE kernel (7.0), RHEL and
  AlmaLinux 9.8 and 10. The abstract scope alone: RHEL and AlmaLinux 9.7. Neither: Ubuntu 24.04's own kernel (6.8) and
  RHEL 9.6 and earlier (JF-783). Docker's containers run on the host's kernel. Where the kernel lacks one, the fence
  applies the other, or none, and JClaw logs one warning a JVM that names what is missing. A kernel lacks both where
  the version query fails or answers an ABI below 6, and one where it answers EINVAL to that one. Where it refuses a
  scope for another reason, or takes it and applying it then fails, or the step cannot start, the run is refused with
  the reason. A probe at the first fenced start of a JVM tells these apart, by applying the scopes, and its answer is
  kept; nothing runs at boot.
- *The helper.* `/usr/bin/perl` where the host has it, through its core `syscall()`, which loads no module; else JClaw's
  own `java` with `tools.MainFenceLandlockLauncher` alone in `data/main-fence-landlock-<pid>.jar`, which the fence opens
  read-only. No native file ships. A command started 0.7 to 0.9 ms later with Perl and 55 to 57 ms later with the JDK
  (medians of 60 starts, twice, in the dev image; 3 to 7 and 84 to 94 ms in JF-783's spike), and 1.2 to 3 and 150 to
  250 ms later in it on a host under a load of about 38, so no figure is a limit. Both take the same arguments and print
  the same messages, so change both. The JDK's flags keep what it does to its own process from the command: `-Xrs`
  leaves SIGQUIT unblocked and `-XX:-MaxFDLimit` the descriptor limit alone, its descriptors are close-on-exec, and it
  takes the command's arguments from `/proc/self/cmdline`, since a Java `String` loses the characters the locale lacks.
  `-Xrs` also has HotSpot start its attach listener with the JVM, so `-XX:+DisableAttachMechanism` goes with it: nothing
  attaches to the step, and it leaves no socket in `/tmp`
  (`MainFenceLandlockTest.onLinuxTheJavaStepOpensNoAttachSocketAndLeavesNoneBehind`).
- *No code ahead of the domain.* What the helper reads as it starts would run first: a module named in `PERL5OPT`
  signaled a process outside from the step before the scopes held (measured). So the step starts with no variable that
  begins with `PERL`, or for the JDK none of `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS`, JClaw's own
  values included, and the command gets its values from the `env` step inside (`MainFenceLandlock.Helper.reads`).
- *The other layers stay.* The scopes are one layer: a command that gets around the step still meets the emptied
  `/tmp/.X11-unix`, the hidden cookies and the signal filter, which are all there is on a kernel without the scopes. So
  the tests of those layers run the fence without the step (`MainFenceLandlockFixture.withoutScopes`); otherwise the
  scopes would refuse first and a layer taken out would go unseen.

`MainFenceLandlockTest` pins the argv, the variables, each answer of the probe, and on Linux both helpers on the running
kernel, with a seccomp program standing in for a kernel without Landlock, for one that refuses a scope and for one that
fails to apply it.
`SandboxSameUserServiceTest` drives the abstract routes, `SandboxSignalTest` and `SandboxJvmAttachTest` the signals,
each with an unfenced control. Green in the dev image (Linux 7.0.14 aarch64, bubblewrap 0.11.1) as uid 1000 and as root,
and as uid 1000 with `/usr/bin/perl` moved away, so that the JDK step ran them all; the routes' tests failed there first
on the fence without the step.

Left open (JF-701) by the same ruling, each measured in the dev image (comment 17508) with an unfenced control through
the same service, which read the hidden file in every case, as uid 1000 and as root. Those on an abstract socket are
open only on a kernel without its scope:
- A server at a path of its own choosing: a fenced `tmux -S /tmp/<x>.sock … run-shell 'cat <file>'`, and the same
  with `TMUX_TMPDIR` in the home folder, printed the file; with `SCREENDIR` in the home folder, a stand-in for screen's
  `~/.screen`, `screen -X screen` had the session write it out.
- A D-Bus session bus, at `unix:path=/tmp/dbus-*` as `dbus-launch` puts it or on an abstract socket: the fenced
  command wrote a `.service` file into `~/.local/share/dbus-1/services`, had the bus reload its configuration, and
  `StartServiceByName` started it outside the fence, where it wrote the file out. Whether a bus is in reach without
  that write to the home folder was not tried.
- Without the scope, any other service on an abstract socket: a stand-in, `socat ABSTRACT-LISTEN:… EXEC:/bin/sh`, ran
  the fenced client's `cat`.
- Without the scope, an X server that admits the user by uid, which is how the stock X11 sessions of Debian, Ubuntu and
  Fedora start: their login scripts run `xhost +si:localuser:$(id -un)`. On Debian and Ubuntu that is x11-common's
  `/etc/X11/Xsession.d/35x11-common_xhost-local`: `/etc/X11/Xsession` sources that folder, lightdm's and sddm's X
  sessions run that file, and GDM's `/etc/gdm3/Xsession` sources the folder too, Ubuntu's after running the `xhost`
  line itself. On Fedora it is xorg-x11-xinit's `/etc/X11/xinit/xinitrc.d/localuser.sh`, which `xinitrc-common` runs
  (Red Hat bug 2212300). All were read from the packages (Debian 13's x11-common 1:7.7+24+deb13u1 and gdm3 48.0;
  Ubuntu 26.04's x11-common 1:7.7+26ubuntu1, gdm3 50.3, lightdm and sddm; Fedora 44's xorg-x11-xinit 1.4.3), not run
  on a desktop. Measured in the dev image as uid 1000, against an Xvfb with a cookie and an xterm: a
  fenced `xdotool` was refused; x11-common's script, run outside as a session runs it, added `SI:localuser:<user>`;
  the same fenced `xdotool` then had the xterm write the hidden file out, on the abstract socket with both mounts in
  place. Such a session's terminals are X clients, so there the fence does not keep a command off the display: only a
  server that checks the cookie is closed, such as an Xvfb started with one (measured) or, inferred, a display
  forwarded by `ssh -X` or a VNC server's display with a cookie. A Wayland session is not started through those scripts
  (inferred: Ubuntu 26.04's `gdm-wayland-session` names none, unlike its `gdm-x-session`), and current mutter, KWin
  and plasma-workspace add no such entry and keep Xwayland's cookie in `/run/user/<uid>`, which the fence hides (read
  from their main branches on 2026-12-07, not run). The KDE bug a review cited for KWin, 442362,
  concerns Xwayland's abstract socket address, not an access entry. An X server resets when its last client leaves,
  which drops the entry, so a by-hand run without an xterm needs `-noreset`. The scope closes this route, since the
  fence already hides the path socket.
- Without the scope, a cookie written while a fenced command runs: `xauth` writes the new file as `<file>-n` and renames
  it over the old one (traced in the dev image), which detaches the fence's bind, as removing JClaw's attach socket
  detaches its (above). Measured as uid 1000 through `ShellExecTool` (JF-782): a fenced background command waiting for
  the cookie file to fill found it empty until an `xauth add` outside, then read the new one and had the xterm write the
  hidden file out; and a fenced loop reading `<file>-n` while `xauth` rewrote the file outside 300 times read a whole
  cookie file. No mount on the file closes this: the bind sits on the file the rename replaces, and `-n` is a new file
  beside it, so only hiding the whole folder would, which for `~/.Xauthority` is the home folder; the bind of the folder
  over itself (above) stops only a rename inside the fence. Likewise a cookie file, an X
  server or `/tmp/.X11-unix` made after the command started is not covered: an Xvfb started later with a new cookie
  file was reached on its abstract socket (measured by hand, JF-701). `iceauth`, which writes the session manager's
  cookie, writes `<file>-n`, unlinks the file and links the new one in its place (traced), which detaches the bind
  too: a command in a bwrap with the file bound to `/dev/null` read the whole new file after an `iceauth add` outside
  (measured). Hiding files when the fence starts cannot close any of this; the scope keeps such a command off the
  display whatever cookie it reads, since the fence already empties `/tmp/.X11-unix`
  (`SandboxSameUserServiceTest.onLinuxTheXDisplayRunsNothingForACommandFencedBeforeXauthRewroteItsCookie`).
- With the scope or without, the session manager, whose cookie `iceauth` rewrites the same way: it listens at
  `/tmp/.ICE-unix/<pid>`, a path socket no scope covers and the fence leaves in place, so a command fenced before the
  rewrite read the new cookie and had xsm run its `cat` outside
  (`onLinuxASessionManagersPathSocketStaysInReachOfACommandFencedBeforeIceauthRewroteItsCookie`, which pins it open).
  JF-796 is to empty that folder.
- A cookie file that no process `sessionCookieNames` reads names by `-auth`, `XAUTHORITY` or `ICEAUTHORITY` and that
  is no home's `.Xauthority` or `.ICEauthority`: a copy the user keeps elsewhere; one a session in a user namespace of
  its own names, a Flatpak app's or a rootless container's; and one only a setgid or setuid program of the session
  names (all inferred). An X server that a process JClaw started runs, such as the Xvfb of a stdio MCP server run
  without the fence, is covered like any other (measured, above). As uid 1000 JClaw reads no other uid's process
  (measured, above), and a root X server's `-auth` file, as under LightDM and SDDM, is one the user cannot read either
  (inferred from its mode).
- A named cookie file deleted, or swapped for a folder, between the scan and bwrap's mount: over a missing path bwrap
  makes an empty read-only file on the host, with any folder missing above it, and over a folder it refuses to start
  (both measured with bubblewrap 0.11.1). The window is the time between the scan and the start, and only the
  session that owns the file, or a command of JClaw's uid, the fence's own included, may delete or swap it; such a
  command can already break the user's other files. Checking again just before the start would narrow the window,
  not close it. A session's cookie in `/tmp` falls in it too: `xvfb-run` removes its folder when its command ends,
  and a fence starting meanwhile leaves that folder behind with an empty file in it (inferred from the measurement
  above). bwrap has no bind that skips a missing destination; `-try` skips only a missing source.
- A fenced start held up by a cookie's path: the scan of `/proc` is bounded (above), but `displayCookies` and
  `renamableFolders` then look each cookie file, and the folders above it, up by path on the thread that starts the
  command, so a home or `/tmp` on a network mount that stopped answering would hold the start, as it would hold the
  command itself (inferred, not measured). The operator accepted this as open on 2026-12-08 (JF-831): bounding the
  lookups would only move the wait from the start to the command.
- A TCP service that runs commands: an `sshd` on `127.0.0.1:2222` that takes `~/.ssh/id_ed25519` ran a fenced
  `ssh -F /dev/null … cat <file>`. `~/.ssh` stays readable so that `ssh` and `git` over SSH keep working; hidden, the
  `sshd` refused the login. An X server listening on TCP is in reach the same way where it does not check the cookie
  (inferred).

Comment 17508 also measured what would close more, at a cost the ruling declined: a network namespace of the fence's
own (the network, and with it the secrets proxy on loopback), and hiding `~/.ssh` (`ssh` and `git` over SSH). Not
measured: a service of another user that admits JClaw's, such as Docker's socket for a member of its group, and a
command still running when tmux's folder is removed outside, which then finds a server made in the new one. The home
folder stays writable, so a command can also leave something a program of the operator's runs later, outside the fence:
a shell's startup file (`~/.bashrc`, `~/.profile`), a systemd user unit or an autostart entry under `~/.config`, a program
in a folder on the `PATH` (`~/.local/bin`, `~/bin`), or a git hook. The operator's ruling of 2026-12-29 leaves these
writable (JF-709): no such list is complete, and the Main Agent could no longer edit them for the operator. So the fence
hides JClaw's own files from a command while it runs, not from what it leaves behind; `shell.sandbox` closes this.

On macOS the same kind of route was open (JF-697), measured on 27.2 with a profile of the fence's shape
(`(allow default)` and the deny of a stand-in hidden folder) and the same call outside as the control: a screen session
started outside ran `cat` of the hidden file for the fenced `screen -X screen`, and the fenced `open` of a throwaway app
bundle started it outside the sandbox, where it read the file. `launchctl submit` was refused (exit 1, no job ran),
while outside it ran the job, so it needs no rule. macOS has no mount namespace, so `mainFenceMacosProfile` refuses the
folders instead, after every grant (`MAC_DENY_SAME_USER_SERVICES`): no read, write, link or connection in
`/private/tmp/tmux-<uid>`, tmux's default folder, nor in `/private/tmp/screens`, where GNU screen built with no socket
folder in the home keeps its `S-<user>` folder, both anchored since root owns `/private/tmp` and the rule keeps each
folder itself from moving, nor in any folder named `.screen`, where macOS's screen 4.00.03 keeps its sessions' named
pipes (`$TMPDIR/.screen`), matched by name since the command can rename the user's temp folder. Then `(deny lsopen)`,
the operator's ruling (comment 17434): `open` of an app, of a file of the app's own type and of a URL of its own scheme
each fails with error -54 and starts nothing, where with no sandbox each started the app (measured on 27.2.1), the cost
accepted; the `browser` and Chrome tools do not run through the fence. A fenced client of a screen session started
outside gets `Cannot access $TMPDIR/.screen: Operation not permitted`, and one of a tmux server started outside
`error connecting to /private/tmp/tmux-<uid>/<name> (Operation not permitted)`, where with no sandbox each had the
session run `cat` of the hidden file (tmux 3.8, Homebrew's build run from a scratch folder, measured on 27.2.1). A
listener standing in for tmux's server in its real folder took no connection at its path, through `/tmp`, a case
variant, `/System/Volumes/Data/private/tmp`, a hard link (refused at `ln`) or a symbolic link, and the socket could not
be renamed nor its folder moved; one standing in for GNU screen's in `/private/tmp/screens/S-<user>` took none at its
path, a case variant, through `/tmp` or through `/System/Volumes/Data` (measured on 27.2.1; only Apple's screen is
installed here, and which folder Homebrew's screen uses was not checked). The command's own tmux gets `TMUX_TMPDIR`, set
through `/usr/bin/env` after `sandbox-exec`, naming a folder in JClaw's temp folder with its links resolved, as Seatbelt
matches it (`fenceTmuxFolder`): `jclaw-fence-<JClaw's pid>`, and for any other fence, a STDIO server's or a coding
run's, that name with the first 8 hex digits of the SHA-256 of its listed files' paths, `lsopen` and its `FenceShape`
grant after a dash (`fenceTmuxName`), no longer since a socket path holds at most 103 bytes and tmux's
`tmux-<uid>/default` under such a folder in the user's temp folder takes 100. `env -u TMUX` goes with it: in a JClaw started in a tmux
pane, `TMUX` names the pane's server, and a fenced `tmux new-session` given neither `-L` nor `-S` then failed with
`error creating /private/tmp/tmux-<uid>/default (Operation not permitted)` (measured with tmux 3.8). The folder is
private, and made at a wrap that finds no folder there, after removing whatever else stands at its name so that the
command's own tmux has a folder to use. That guarantees nothing, since a command can put a link back at any time:
what keeps the refused folders out of reach is the
deny rules, which hold wherever a link leads (the symbolic link above). Where the folder cannot be made the command
still runs and only its tmux fails, and where `java.io.tmpdir` is not an absolute path the command gets
`env -u TMUX_TMPDIR`, so its tmux meets the refused default folder: the fence's rules hold either way, so neither refuses
the command. A server it starts runs behind the fence and serves the later commands too, until JClaw restarts and names
a new folder (measured with tmux 3.8). The fence then refuses the old folder (`macDenyOtherFenceFolders`), as it refuses
every fence's folder but the command's own: a server there runs a client's command behind the rules of the fence that
started it, an earlier JClaw's, whose rule against an attach names that JClaw's pid, so a fenced command could have it
run `jcmd <the new pid>` and read from memory what the fence hides on disk; or a fence that may read more. With that
rule removed, a fenced `tmux -S` to a server in another fence's folder had it `cat` the hidden file; with it, the client
gets `error connecting to <socket> (Operation not permitted)`, and a stand-in listener in such a folder took no
connection at its path or through `/System/Volumes/Data`, and the folder could not be renamed nor the socket hard linked
(measured on 27.2.1). The rule matches the folders by name, `jclaw-fence-` anywhere in the path, since the command can
move the temp folder, and grants nothing: `require-not` spares the command's own folder, which keeps whatever the rules
before it say, so a temp folder the command linked into JClaw's own folders before the wrap resolved it opens nothing
there. Inside its own folder a second `jclaw-fence-` is refused too: a command can move the temp folder aside, have the
next wrap make its folder afresh and move the old temp folder, with an earlier JClaw's folder in it, inside. Under a
deny of every fence's folder followed by an allow of the command's own, the fenced client then reached that server; under
this rule it did not (measured on 27.2.1). Making the folder removes each fence folder of a process no longer running,
with what it holds as deep as tmux's layout (`tmux-<uid>/<socket>`), but keeps a socket or a pipe, with the folders
leading to it: a tmux server that fence started may still listen there, for the operator to reach. That sweep runs
outside the fence, in the temp folder, which commands write, so it removes each entry by its name in a folder it holds
open (`SecureDirectoryStream`, `emptyFolder`) and never follows a link: a delete by path, after a walk, let a command
swap a folder for a link to JClaw's files between the two and have a file there deleted (a racing thread won in 8,831
and in 10,152 tries, while against the open-folder sweep it won none of 200,000). A screen session cannot start inside
any Seatbelt profile here, even a bare `(allow default)` (`screen -dmS` returns 0 and no session appears), so the
command had none of its own to keep. A custom agent's run and one either key confines refuse screen's folders the same
way (JF-712, below), but not tmux's, whose socket their socket rules already refuse.
`SandboxSameUserServiceTest`'s `onMacAScreenSessionStartedOutsideRunsNothingForAFencedCommand`,
`onMacATmuxServerStartedOutsideRunsNothingForAFencedCommand`,
`onMacATmuxServerAnEarlierFenceStartedRunsNothingForAFencedCommand` and `onMacTheFencedCommandsOwnTmuxRunsInAFolderOfItsOwn`
(the tmux ones skip where tmux is not on the `PATH`) and `SandboxLocalServiceTest`'s
`onMacTheMainAgentsFencedCommandReachesNoSocketInTmuxsFolder`,
`onMacTheMainAgentsFencedCommandReachesNoSocketInGnuScreensFolder`,
`onMacTheMainAgentsFencedCommandReachesNoOtherFencesTmuxFolder`,
`onMacTheMainAgentsFencedCommandsOwnTmuxListensInAFolderOfItsOwn` and
`onMacTheMainAgentsFencedCommandCannotHaveLaunchServicesStartAnApp` probe each with an unfenced control,
`ShellExecSandboxTest` covers the folder's cases and the sweep, and
`SandboxSameUserServiceTest.theFencedCommandKeepsTheNetworkTheHomeFolderAndPs` runs on both platforms. After
`(deny lsopen)` comes `(deny appleevent-send)` (`MAC_DENY_APPLE_EVENTS`), the operator's ruling (JF-708 comment 17542),
for a STDIO server too. macOS already refused a sandboxed sender's events: a fenced Open Documents sent to a throwaway
applet started outside came back `-10004`, a privilege violation, and ran nothing, where unfenced the applet copied the
hidden file; a read sent to Finder, whose consent the operator had given, came back the same, and so did Open Documents
under a bare `(allow default)`. But an event that needs the operator's consent, as a handler of the applet's own did,
waited on it: nothing ran within 20 s, and a consent dialog appeared on screen, whose Allow would go to the responsible
app, for code outside the fence to use later (inferred). Under the rule every event, to the applet and to Finder, fails
within a second with `-600`, and the handler's event no longer waited. AppleScript that targets only itself
(`do shell script`, `path to home folder`, arithmetic, `current date`, `get volume settings`, `the clipboard`) gives the
same output with and without the rule, and `open -a` of a document to an app already running still delivers it, since
LaunchServices sends that event, not the command (all measured on 27.2.1, the last with a profile of the fence's shape).
`SandboxSameUserServiceTest.onMacAnAppStartedOutsideRunsNothingForAFencedCommandsAppleEvent` pins the refusal by its
`-600`, which macOS alone does not give, with an unfenced control in which the applet copies the hidden file, and
`onMacAFencedCommandsAppleScriptStillRunsWhatNeedsNoOtherApp` what stays. Not checked: whether an event to a target with
no prompt pending raises none at all, and `do script` to Terminal, which was not running. Left open (JF-708), the
operator's ruling (comment 17542), each measured on 27.2.1 through the Main Agent's `exec` reading the hidden file
fenced and unfenced alike: a tmux server or a screen session at a path of its own choosing (`tmux -S`, a `TMUX_TMPDIR`
the command names itself, or a screen session in a `SCREENDIR` with another name; a `TMUX_TMPDIR` passed in `exec`'s
`env` loses to the fence's own folder), as the user guide says, since refusing every Unix socket but a short list would
also take Docker Desktop's, the ssh-agent's, gpg-agent's and the operator's own tmux sessions; and a throwaway `sshd` on
a loopback port taking a key the fence can read, standing in for Remote Login's taking the operator's key in `~/.ssh`,
which the fence leaves readable. Remote Login is off by default, and off on the Mac measured, and hiding `~/.ssh` would
cost the Main Agent ssh, scp and git over ssh with the operator's identity (both costs inferred).
`shell.macAutomation`, off by default, lifts the two rules for the operator (the operator's ruling of 2026-12-29,
JF-1683): the Main Agent may have full access to the Mac's apps and automation tools. `ShellExecTool.macApps` decides per
run: only behind the fence, so `shell.sandbox` wins where it confines, and only on the operator's own turn, since on a
guest's it would hand a stranger what the fence hides. The fence then leaves LaunchServices open, which `open` needs, and
runs `osascript`, `automator` and `shortcuts` outside it (`MAC_AUTOMATION`), by the `no-sandbox` rule the process viewers
have. Nothing less works for the first two: macOS refuses a sandboxed sender's events under any profile, and a sandboxed
`automator` answers "Sandboxed applications cannot use Automator.framework to run workflows". `screencapture` and
`shortcuts list` worked behind the fence as it was. Every other program stays fenced, which guards against a mistake, not
against intent: `do shell script` runs anything outside. The five commands pass the allowlist while the switch counts, or
a standard install would refuse them, and such a run has a tmux folder of its own, so no other fence's command reaches a
server it started. macOS asks the operator's consent in the name of the app JClaw was started from (the live JVM's
responsible process was the terminal app), and a process whose starting app has quit is responsible for itself, so macOS
would then name Java (measured with a `sleep` an applet left behind; the dialog itself was not seen). All measured on
macOS 27.3. `SandboxSameUserServiceTest`'s `onMacTheOperatorsSwitchLetsTheMainAgentsCommandsOpenAndControlAnApp` and
`onMacACommandKeptFromOtherAppsIsToldWhy` pin both sides.
As on Linux, the home folder stays writable (JF-325), so a command can also leave something that runs later outside the
fence: a plist in `~/Library/LaunchAgents`, which launchd loads at the next login, a shell's startup file (`~/.zshrc`,
`~/.zprofile`, `~/.bash_profile`, `~/.profile`), a program on the `PATH` or a git hook. By the same ruling these stay
writable (JF-709).

**Claude Code inside a coding run asks before nothing (JF-1249).** JClaw starts it in `bypassPermissions`
(`HarnessPermissionMode`), so the sandbox each case below gives the run is the only thing limiting what an
unreviewed action can do there.

**A coding run `subagent.acp.sandbox` does not confine starts behind the coding-run fence (JF-1241).**
`SubagentAcpRunner.Workplace.confine` never starts a harness unconfined: an approved edit of JClaw's own files gets
`wrapJclawEdit` (below), or this fence in the checkout where its approved fence is a developer's (JF-1248), a run the
key confines gets `wrap` around its own folder, and any other run gets `HarnessSandbox.wrapCodingRunFence`,
`MainFence.codingRun` behind `wrapFenced`. That fence hides
`SandboxHiddenRoots.secrets()`, the backup folder included, and keeps only the secrets proxy's trust folder read-only,
so a run the operator asks to work on JClaw does so as a developer's session does under AGENTS.md: a worktree under
`.claude/worktrees/`, its build and tests, commits and the fast-forward landing (the operator's rulings of 2026-12-18).
The rest of the Main Agent's fence holds (JF-684's and JF-697's rules, JClaw's own attach socket, JF-793's scopes on
Linux, so a run cannot stop a server it did not start), the programs a
loosened stdio MCP server runs are locked against it, its runners getting caches of their own as the Main Agent's
commands do (JF-731), and it fails closed: where no sandbox starts the run is refused, so `DependencyHealth` checks the
sandbox once a harness command is set. It stops direct reads of the secret folders only: a run that can write what
JClaw loads at its next start (the checkout, `/opt/play1`, `~/.gradle`) can still reach them after a restart, the
operator's choice for a sandbox-off install. Each shape of the fence (`FenceShape`) hashes a `fenceTmuxName` of its
own, so a process behind one reaches no tmux server another started, whichever of the two does more.

**JClaw's own `.git` and `.claude` are hidden from every process whose sandbox is on (JF-1241).**
`SandboxHiddenRoots.repository()` names them in `Play.applicationPath`, and `SandboxHiddenRoots.confined()`, which is
`current()` with them, is what the key's profile (`macos`, `linuxArgv`), a custom agent's run
(`customAgentHiddenRoots`) and a script (`wrapScript`) hide. A stdio MCP server's fence hides them on top of the Main
Agent's (`FenceShape.MCP_SERVER`), and an approved edit's strict fence hides them (`JclawEditFence.strict`). Git and Claude Code run the hooks the two name as the operator, and `.claude/worktrees/` holds every
worktree's code, `certs/.env` and test data. The Main Agent's commands keep them read-only while `shell.sandbox` is off
(JF-325, the operator's ruling of 2026-12-18). With `.git` hidden, `git` run inside the checkout, where a coding run's
own folder lies, finds no repository. On Linux a hidden root needs a folder for its tmpfs (`linuxHiddenRoots`), so a
`.git` that is a file, in a JClaw run from a git worktree, stays readable there. A bundle install has neither: its files
are `git ls-files` less `.distignore`, which drops `.claude/`. `JclawRepositorySandboxTest` pins each profile, probes
each fence on the host and pins the bundle's list; `AcpWorkdirTest` drives both kinds of run through a real spawn, the confined kind on macOS alone, since a
confined Linux run sees neither `/tmp` nor the home folder, where its stand-in harness lives.

**A coding run the operator approved to edit JClaw's own files gets the fence `subagent.acp.sandbox` picks, never a
looser one than the operator approved (JF-339, JF-1248).** `subagent_spawn` with `editJclaw=true` starts the harness in
the checkout (`Play.applicationPath`), not a session folder. While the key confines coding runs
(`subagent.acp.sandbox=true`; only the operator's web chat asks, so `untrusted` never confines this run),
`JclawEditFence.current` is `strict()`, described below, and so it is on a bundle install, whatever the key says
(`developersFenceApplies`, which takes a folder with a `.git`, file or directory, for a source checkout): a bundle has no
repository or source, so a developer's fence there would buy the run nothing but writes to `lib/` and `precompiled/`,
which JClaw loads at its next start; no request gets that far there, as `refusalHere` refuses it first (below,
JF-1102). Otherwise it is `forDeveloper()`, whose `developer` flag sends
the run behind `wrapCodingRunFence` (above) in the checkout: only `SandboxHiddenRoots.secrets()` hidden, nothing read-only,
so the run works on JClaw as a developer's session does (the operator's rulings of 2026-12-18), and the approval prompt
states that fence (`JclawEditApprovals.Request.developer`), flagging `.git/`, `.githooks/`, `.claude/`, `conf/`,
`lib/`, `precompiled/` and the workspace root under _Used outside this run_. `JclawEditFence.launching` picks the
fence at the start: the developer's only where the approved fence and the current one both are, else the strict one
keeping what the approved one kept, so a setting turned on while the request waits, or off after a strict approval,
never loosens the run; `wrapJclawEdit` refuses a developer's fence. The rest of this section is the strict fence, where
the only thing between the run and JClaw's secrets is `HarnessSandbox.wrapJclawEdit`. It is a coding
run's sandbox around a different write root: the whole checkout. `JclawEditFence.hidden` (`SandboxHiddenRoots.secrets()`:
data, certs and logs, the backup folder, kept skill files, `.skill-staging`, `.mcp-runner-files`, plus the workspace
root, whose persona files an agent's own edit waits on the operator to change) can be neither read nor written.
`.git/` and `.claude/` are hidden as well (JF-1241): git reads and runs what `.git/` names as the operator at the next
command or commit (the operator's ruling D6a on JF-339), and Claude Code runs the hooks `.claude/`'s settings name, the
gitignored `settings.local.json`'s included, as the operator on every tool call in the checkout or a worktree under
`.claude/worktrees/` (the operator's ruling of 2026-12-05 on JF-339); `JclawEditFence.READ_ONLY` still names them, for a
fence built around another checkout. `JclawEditFence.readOnly` can be read but not written: `.githooks/`, which git runs
at the next commit, `bin/policy-guard.mjs`, the hook the tracked settings name, and `bin/select-tests.mjs` and
`bin/jira-release.mjs`, which the pre-push hook and `/deploy` run from the checkout (JF-1498). Every other path git
ignores is read-only too, since much of it runs outside the run and `git diff` shows none of it (the operator's rulings
of 2026-12-06 on JF-339): `JclawEditFence.around` asks git when the fence is built (`GitCheckout.ignoredPaths`, `git
ls-files --others --ignored --exclude-standard --directory`, with `GIT_CEILING_DIRECTORIES` so a broken `.git` never
yields an outer repository's list), so `lib/` and `precompiled/`, which JClaw loads at its next start, `public/spa/`,
the web interface the operator's browser loads, the sidecars' Python environments, and `frontend/node_modules/`, whose
lint-staged the pre-commit hook runs, are kept with whatever `.gitignore` adds later. A checkout git cannot list refuses
the run before the operator is asked; a folder with no `.git`, as on a bundle, keeps `JclawEditFence.READ_ONLY` alone.
The listing names only what exists, so an ignored path made later is covered only where `READ_ONLY` names it (the code
above, `public/spa`, `public/apps`, `.sandcastle/node_modules`, and what a tool the operator runs in the checkout loads on
its own: `.mcp.json`, `.agents/`, `.vscode/`, `.idea/` and `frontend/.env`), and then only on macOS; JF-832 closes the
Linux gap for now by refusing the run there. Each entry is kept
at its own path, the folders above it resolved, and a link also at the path it leads to when that is in the checkout and
neither hidden nor open: measured on macOS on 2026-12-08, a rule on a link's path stops its removal but not writes
through it, and one on its target the reverse. Three kinds of ignored path are left out: the hidden folders, the
test-result folders (`JclawEditFence.TEST_RESULTS`), which the run writes in place, and `JclawEditFence.ownCopies`: `.gradle/` and `build/`, whose configuration cache the next build loads and whose
classes `jclaw.sh` runs, `tmp/`, whose `javac/` and `bytecode/` classes Play loads at its next start, and
`frontend/.nuxt/`, whose ESLint configuration the pre-commit hook imports. The run never changes those in the checkout.
The approval prompt's _Read only_ row lists `READ_ONLY` and `ownCopies`, those that exist, and states every other path
git ignores in one line, which counts them and names the test-result folders as the run's to write
(`JclawEditApprovals.Request.ignoredReadOnly` and `ignoredWritable`; `JclawEditFence.namedUnchanged` and
`ignoredUnchanged` split them), since in a developer's checkout they run to about 90 (88 on 2026-12-08, beside 15 named
entries that exist; the operator's ruling of 2026-12-08 on JF-339, deciding what the 2026-12-05 and 2026-12-06 rulings
proposed for it). An ignored folder that holds a named entry is listed in its place, and an ignored
link is counted once, with what it leads to only as far as git ignores that too (JF-877), so the count is git's own,
a folder standing for all it holds: git also lists each entry of one that only its own `.gitignore` ignores, as a Ruff
cache.
On Linux each gets an empty tmpfs of the run's own, with Gradle's user home in its home tmpfs. On macOS, where Seatbelt
cannot put another folder at a path, the run's Gradle keeps its own state in the run's temp folder
(`HarnessSandbox.newJclawEditGradleHome`: `GRADLE_USER_HOME`, a `gradle.properties` moving the project cache there with
the daemon off, an init script moving every build folder there), while `tmp/` and `frontend/.nuxt/` are only
unwritable, so `nuxi prepare` and a Play test JVM, which takes its number in `tmp/test-jvms`, fail there. `logs/` stays
hidden, as `SandboxHiddenRoots.secrets()` hides it from every confined run: logs written before `SecretRedactor`'s mask
can hold lines that carry credentials (the operator's ruling of 2026-12-08 on JF-339, amending the 2026-12-06 one, which
listed it as scratch). Measured on macOS on 2026-12-06, before `tmp/` was closed: a confined Claude Code run compiled the
checkout and ran a test class, while its writes to `lib/`, `precompiled/`, `node_modules/.bin/`, `.gradle/` and `build/`
were refused; a fresh Gradle home costs about 80 s and 650 MB for the first build (the wrapper's distribution and every
dependency), 6 s for the next, and stays until macOS's dirhelper clears the temp folder. Vitest cannot run there either:
Vite writes `node_modules/.vite-temp` and the Nuxt test environment `node_modules/.cache`, which the read-only rule
refuses; `vue-tsc` runs. So the run leaves its changes uncommitted, and no folder above an unchanged entry (`bin/`,
`frontend/`, `public/`, a sidecar's folder) may be moved aside, which would carry the entry away from the path its rule
names, to be changed and moved back. On macOS no `.git` may be made or changed at any depth of the checkout, in any
case, as a folder, a file or a link (the same day's ruling), since the operator's git would run the hooks and
configuration of one made in a folder they run git from. Seatbelt checks the paths a rename names, not what they hold,
so a folder holding a `.git` that the run builds in its temp folder and moves in is not caught; Linux has no such rule,
since a mount covers a path, never a name, which JF-832 closes for now by refusing the run there. `conf/` stays
writable, as under the `MainFence`, since editing JClaw includes its configuration. On macOS the run also writes its
harness's own state (`HarnessAdapter.sandboxAllowances`, `~/.claude` and `~/.claude.json` for Claude Code) and the
shared temp folders, which the approval prompt names (`HarnessSandbox.jclawEditWritableOutside`). The operator unwound
JF-833 on 2026-12-08: fencing every route by which a coding agent could affect the code it edits does not converge, so
the operator's approval and review of the diff are the control. So these stay writable to an approved run, accepted on
that ground, and an audit need not raise them again: `sidecar/` and the root `pyproject.toml` and `uv.toml`, which
`LocalSidecarDaemon`'s `uv run` reads at a sidecar's next start; `jclaw.sh`, which a restart and an upgrade run;
`.sandcastle/` but its `node_modules/`; `conf/mcp-app-input-relay.js` and `conf/browser/`, read at first use; `public/`
but `spa/` and `apps/`, which Play serves; `.codex/`, whose hooks Codex runs; and the operator's `~/.claude` and
`~/.claude.json`, whose user-level hooks and MCP servers the operator's own Claude Code sessions start unconfined. The
follow-ups were dropped the same day: JF-834, JF-845, JF-849, JF-850 and JF-851. On macOS the profile is `keyConfinedMacosProfile`'s with the run's own attach folder (JF-682's
unix-socket and signal denies, JF-695's attach rule and `(deny lsopen)`), started through `/usr/bin/env
DIRHELPER_USER_DIR_SUFFIX=<name>` as any key-confined run is, then the read-only rules; so the run attaches only to the
JVMs it starts, never to another install's JClaw, an IDE, a Gradle daemon or JClaw's own new JVM after a restart. On
Linux it is the coding run's bwrap argv in a user namespace, a PID namespace and a session of its own, with runtime
folders of its own, the read-only entries bound read-only over the checkout, its own copies under a tmpfs, and each
folder above an unchanged entry bound onto itself right after the checkout, since the kernel renames no mount point (bwrap binds only a path that exists, so a missing `.githooks/` stays
writable there, while the macOS rule covers it either way; JF-832 closes this for now by refusing the run on Linux). Each
folder above a hidden one in the checkout stays in place as well (JF-1610, above). Without those denies the run could signal and attach to
JVMs whose memory holds what the hidden folders hide, and act through any local service. It fails closed: where no
sandbox starts, the operator is not asked at all (`HarnessSandbox.jclawEditUnavailable`, D18, which also checks that git
lists what the checkout ignores, that no state path the start would open is linked into a hidden folder and, on macOS,
that the run's folders can be named and made), and one lost while the request waits fails the run on approval. The record
sends the operator to Settings › Coding only where no sandbox starts (reason `sandbox`); one that starts but cannot
confine this run (reason `not_confinable`) is put in the record's own words, which Settings does not have. The
fence is worked out again at launch and keeps what the approved one kept read-only (`JclawEditFence.keeping`, through
`Approval.fence`), so nothing the prompt listed as read-only becomes the run's when it goes while the request waits,
and an ignored path made meanwhile is kept too.
`JclawEditSandboxTest` probes it on the host, beside an unconfined control run of the same script, and pins the profile
text and the bwrap argv on every host; `JclawEditSpawnTest` probes it through the spawn on macOS, in batch and json
mode, with `subagent.acp.sandbox` on, and a developer's fence with it off.
Three refusals come before the operator is asked, each with a `not_asked` record whose reason the chat page words
(`JclawEditApprovals.refusalHere`, the operator's rulings of 2026-12-08, JF-832, and of 2026-12-15, JF-1102). On Linux (`HarnessSandbox.jclawEditOnLinux`,
reason `linux`) the run is refused whatever `subagent.acp.sandbox` says, since the fence there has the two gaps above,
no rule against a `.git` made below the checkout and a `READ_ONLY` entry that does not exist yet left writable (JF-339
comment 18431, finding 2), and a harness installed under the home folder, or the Node.js it runs on, cannot start
inside it, since the run's home folder is an empty tmpfs (JF-830). The bwrap argv above stays, pinned by its tests, for
when the gaps close. Where `Play.applicationPath` holds no `.git` (reason `not_git_checkout`), as on a bundle install,
the run is refused whatever `subagent.acp.sandbox` says: git shows the operator no diff of its changes, the review the
approval rests on, the fence keeps only `READ_ONLY` (`JclawEditFence.around`), and a bundle ships no `app/` or
`frontend/` source (`.distignore`), so the run could change only what runs: `sidecar/`, `jclaw.sh`, `framework/` or a
program at the bundle root, which `jclaw.sh` puts first on `PATH`. A `.git` file, as in a worktree, counts, as
`isSourceCheckout` takes it, and `Approval.recheck` checks again, so a `.git` gone while the request waits fails the
run; a test stands in for the folder with `JclawEditApprovals.callWithApplicationFolderForTest`, as the test runner's
checkout always has one. That covers both checks and the fence each works out, not the launch, which works in
`Play.applicationPath`, so a test must not let an approved run start under it (JF-877).
While JClaw runs in DEV mode (reason `dev_mode`), Play reloads changed `app/` classes,
`conf/routes` and templates at the next request, so an approved edit would run inside JClaw, with its secrets, before
the operator read the diff. The check reads `Play.mode` when the request is made, not a setting: every reload Play
makes is gated on DEV mode, and a precompiled start (`-Dprecompiled=true`, as `jclaw.sh start`, a bundle and the
operator's instance make) runs in PROD, which `Play.init` forces. The refusal names DEV mode and says a production
start allows the run. All three come before the refusals a turn draws (not the web chat, outside content read), whose
advice could not help on such a host: Linux first, which neither a git checkout nor a production start would change,
then the folder, which a production start would not. So these runs need macOS, a git checkout and JClaw in production
mode. Production mode stops Play's reloads only: a sidecar
(`LocalSidecarDaemon`) that starts after an approved run starts from the `sidecar/` folder the run could write, which
is neither `READ_ONLY` nor listed as used outside the run, so edited sidecar code can run before the operator reads
the diff in either mode. The test runner starts JClaw in DEV, so a test that asks binds
`JclawEditApprovals.callWithPlayModeForTest(Play.Mode.PROD, …)` on the thread that spawns; a stand-in for the sandbox
(`setCustomAgentOverrideForTest`) also lifts the Linux refusal, as it replaces the fence the refusal is about.

**Every stdio MCP server starts behind the same fence (JF-396).** The operator and the Main Agent both add servers, so
an unfenced server would be the Main Agent's route around its shell's fence. Both places that start one, the
connection manager and the Test probe, build its start through `mcp.McpServerFence.start`, which calls
`HarnessSandbox.wrapMcpServer`: the `MainFence` above, plus the files the operator lists in the server's
`fenceReadable`, opened read-only after their folder is hidden (a Seatbelt `subpath` that names the file, a bwrap
`--ro-bind` over the tmpfs). A listed path must lie in one of the hidden folders and never be `certs/.env`, which holds
the key every stored credential is encrypted under; the list is checked again at every start. `runUnfenced` starts the
server as it is, for a program that cannot run in a sandbox: on macOS, Chrome's own child-process sandbox cannot start
inside any Seatbelt profile, even a bare `(allow default)`, which is the `browser` tool's verdict below, measured again
on chrome-devtools-mcp 1.13.0 (2026-11-17), while peekaboo and computer-use keep screen capture and accessibility under
the fence. On Linux JF-793's scopes hold for a server too, so one that must signal a program outside it or use an
abstract socket, such as one that drives a window on the operator's X display, needs `runUnfenced`. On macOS JF-697's
rules reach a server too, so the Main Agent cannot add one as its route around them: a
server cannot have LaunchServices start an app, send an Apple Event, nor reach a tmux or screen server started
outside, and one that must
reach such a server needs `runUnfenced` (the operator's ruling, JF-697 comment 17480). One that must only open an app,
a file or a URL gets the narrower `mayOpenApps` (JF-718): its profile is the fence's without `(deny lsopen)`
(`MainFence.launchServices`), so the server's own process is still refused the hidden folders, the tmux and screen
folders, Apple Events and JClaw's attach socket. That bounds what the Main Agent gets from the server's other
tools, not what the
server can do: an app LaunchServices starts runs outside the fence, and the fence leaves the home folder writable, so
the server can write an app there and open it, and that app reads the hidden folders (the route JF-697 comment 17434
measured with a fenced `open -g -n`). Through a server whose tools open what they are given, the Main Agent can do the
same. So the switch takes the same trust in the server as `runUnfenced`; what it keeps is the lock on how the server
starts and the tmux folder below. On Linux it changes nothing. A server with listed files or `mayOpenApps` gets a tmux
folder of its own (`fenceTmuxName`), which the Main Agent's commands cannot reach, since a tmux server it starts there
reads those files, or opens an app, for any client. Only the operator sets any of the three, and while one holds only
the operator changes the server's transport, command, arguments or environment (`McpServerFence.changeRefusal`,
`startChangeRefusal`).
The start lock does not reach the files the server's program is made of, and a command behind the Main Agent's fence
could change them: measured on macOS 27.2.1 and in the dev image (bubblewrap 0.11.1, uid 1000), it rewrote in place
the package `npx` keeps in `~/.npm/_npx`, the environment `uvx` keeps in `~/.cache/uv` and a script in the home
folder, and the server's next start ran each change with what the operator let the server do. uv reuses a changed
environment unpinned, under `@latest` and under `--refresh`, and a fenced command can end the server with a SIGTERM,
after which the connection manager starts it again. So while any stdio server is loosened, `mcp.LoosenedServerPrograms`
locks what its start runs (JF-731, the operator's ruling of 2026-12-07) for every process behind the Main Agent's
fence: its commands, a stdio server the operator has not loosened, which the Main Agent can start with a command of
its own, and a loosened server that still runs behind the fence, which gets every other loosened server's lock in full
(`startFor`), so it cannot take on another's wider trust. Where its npm or uv runner would write a cache, or uv's tools
or Pythons, that another loosened server's start runs from, it starts with runner files of its own in
`.mcp-runner-files/<id>` under the workspace root (`asTheyRun`, `ownRunnerFiles`; a variable its own settings set
stands), so its first start downloads again. Every sandbox hides `.mcp-runner-files`
(`WorkspaceFiles.mcpRunnerFilesRoot`, one of `SandboxHiddenRoots` and of `ownSecretFolders`), and only that server's
fence opens its folder, for reading and writing (`MainFence.ownFolders`: on macOS an allow after the hidden folders'
deny, with the hidden folder's own metadata, since BSD `mkdir -p` stops at a folder it cannot stat, measured; on Linux
a bind over their tmpfs), so no other process behind the fence fills it with a package before the server first starts
from it, and `startFor` removes a link at either name before making it; two loosened
servers sharing one uv project cannot move it, so a fenced one cannot sync the other's `.venv`. Locked, as the
server's `PATH` finds them (for one run unfenced, JClaw's own `PATH` too, which the JDK searches for the command): the
command and each interpreter a `#!` line names, four deep, read as each kernel reads it (`shebang`, measured on macOS
27.2 and Linux 7.0.14): macOS splits the line at spaces and tabs, ends it at a `#` as at a newline (measured on 27.3)
and starts no script whose first 512 bytes hold neither; Linux passes the rest of the line to the interpreter as one
argument, so `env` runs a program only when that argument is one word (`env python3 -u` names `python3 -u`, which env
then looks up whole), and a line with no newline in its first 256 bytes keeps 255 of them and starts only if the
interpreter's name ends inside them.
env looks its program up on `-P`'s folders on macOS, else on a `PATH=` the line assigns, else on execvp's default once
`-i` or `-u PATH` leaves none, and from the folder `-C` names (measured with macOS 27.3's env and uutils 0.10.0's), so
the program is locked there, not on the server's `PATH`. What that program starts in its turn, such as the interpreter
its own `#!` line names, npm's node or uv's Python, is locked on the `PATH` env leaves it (`Run.inherited`), which `-P`
does not change (measured on macOS 27.3). JClaw's own `PATH` finds the command of a server run unfenced and nothing that
command starts, whose `PATH` is the server's. One reader, `EnvReader`, reads env's words on a `#!` line and in a
server's own command, so `-S python3 -u`, `-Spython3`, `--split-string=python3` and a quoted or `\_`-parted string all
name `python3` (JF-859). `Collector.follow` takes each env, on a line or as the server's command, to what it runs, an
env under env too, so `env FOO=1 node server.js` locks what `node server.js` does and `env npx` what `npx` does, npm's
files included (JF-1483); the refusals at a save below read the runs it collected, so they judge what the lock holds.
env is known by the file a link leads to and by its name: `env`, or the name a package gives it
beside a system env of another make, GNU's `genv` (Homebrew, MacPorts) or `gnuenv` (Ubuntu 26.04, the dev image's),
uutils' `uu-env` (Homebrew, MacPorts, Arch) or `uenv` (Homebrew before 2026). A copy of env under any other name is not
known as one. What the line runs is a `Run`, as the server's own command is: its words, then the script and the script's
own, in the environment and the folder env gives it. The script goes by the name it was started with, as the kernel
hands it on, so where a relative path started it and the line's `-C` or uv's `--directory` has it read from another
folder, the file there is locked (measured on macOS 27.3, with uv 0.9.9 there, and in the dev image). So everything
below that a server's arguments name or a runner reads is locked for the words of a `#!` line too, such as the module
in `env -S node --require /srv/x.js` or uv's cache and project files for `env -S uv run`.
Each link a lookup passes through is locked where the process could repoint it, among the folders above too, such as a
`current` folder link or Homebrew's `opt/<formula>`, and followed to its end, so a link the process cannot replace that
leads through one it can locks the second, up to the 40 links Linux follows in one lookup (macOS follows 32; each
started a program through that many links and refused one more, measured on macOS 27.3 and in the dev image on Linux
7.0.14); the folder holding each is pinned;
the installation above a program's `bin` folder (npm's package for `npx`, the node beside it), or only
the program's own file where that folder holds many programs' (`/`, `/usr`, `/usr/local`, `/opt/homebrew`,
Linuxbrew's, the home folder, `~/.local`, `~/go`, `~/.cargo`, `~/.bun`, `~/.deno`), or in a conda environment (one
holding `conda-meta`) its `bin` and `lib`, not its other environments or package cache; `~/.volta` is locked whole,
since its programs are shims running what its `tools` folder holds. Also the same name in every `PATH` folder ahead of
where it was found, or in every folder where it was found nowhere; each argument naming a file, a `--name=value` one's
value included, against JClaw's working folder and the folder uv's `--directory` names. For `npx` and `npm`, told
apart by the file the command leads to (`npmRunner`), since npm's `npx-cli.js` ran as npx and its `npm-cli.js` as npm
under any name (measured, npm 11.21.3 and 12.2.1), else by the name it is called by: their
cache and user and global configuration; for each global prefix npm may take (`--prefix`, `npm_config_prefix`,
`PREFIX`, the `prefix` in npm's own `npmrc` as Homebrew writes it or the user's, and the folder above the `bin` of the
`node` on the server's `PATH`) its `lib/node_modules`, `etc/npmrc` and the program `bin` holds for the command, which
an unpinned `npx` runs before any download (measured, npm 12.2.1); and `.npmrc`, `package.json` and `node_modules` in
JClaw's working folder, in the folder `--prefix` names and in every folder above, since npm takes its project from the
nearest folder holding either of the last two, or one further up whose `package.json` names it a workspace, and runs a
`node_modules/.bin` program there first (measured). For `uvx` and `uv`: their cache, data (tools and Pythons) and
configuration; the Python uv runs a tool with, `python3` and `python` as the server's `PATH` finds them and one
`--python`, `-p` or `UV_PYTHON` names by path; and `uv.toml`, `pyproject.toml`, `uv.lock`, `.python-version` and
`.venv` in JClaw's working folder, the folders `--directory` and `--project` name, and every folder above, less
`.python-version` for `uvx`, which reads none there, unlike `uv run` (uv 0.9.9, measured 2026-12-08). npm's and
uv's own options in the arguments add to what the environment and the defaults name rather than replace it, since an
option after the command a runner runs is that command's and the lock cannot tell them apart; past a `--` none is
read. `MainFence.withPrograms` keeps a lock off the fence's own paths: one that is or holds the program files, the
workspaces or a hidden folder, one in a hidden folder, and one already read-only, such as a project file in JClaw's
own folder. `lockFor` applies that filter (`mayLock`) before it leaves a path in a locked folder to that folder's
lock, so a program whose installation folder holds JClaw's own keeps its own file locked. Each folder above a locked
path that the process could rename or make is pinned, and each above a link a lookup passes through in a folder the
process could not write: nothing replaces that link in place, but it moves with its folder, and a fenced command renamed
such a folder and made another holding a link of its own on macOS and Linux alike until JF-797 pinned it. A folder's mode
bits protect nothing in it from the user who owns it (JF-829): on macOS 27.3 and in the dev image (bubblewrap 0.11.1,
uid 1000) a command behind the Main Agent's fence, one under `shell.sandbox` and a custom agent's each ran `chmod u+w` on
an owned folder at mode 0555, then repointed a link in it, put a program ahead of a server's, made a missing settings
folder and moved a script's folder. So every such question goes through `HarnessSandbox.couldWrite`, true for an owned
folder at any mode, which `renamableFolders` asks for the cookies too; never ask `Files.isWritable` alone there, nor
`FileStore.isReadOnly`: on Linux it answers for the outermost folder on the same device, and said read-only of a folder
mounted writable inside a read-only one, as systemd's `ReadWritePaths` leaves it, where `chmod` worked (measured in the
dev image). So an owned folder that truly is mounted read-only counts as writable, and a loosened server's start through
a link in it is refused on Linux until its settings name the real path. On macOS a locked path is
`(deny file-write* file-link (subpath …))` after the workspaces' write grant and a pinned folder
`(deny file-write-create file-write-unlink (literal …))`: append, create, a case variant (of a missing path too),
renaming the folder, a hard link out, a write through a link, a `cp -c` clone, `chmod` and `/System/Volumes/Data` were
refused, a file beside written. On Linux a pinned folder is bound onto itself, since the kernel renames and removes no
mount point, in one run with the folders bound above the cookies, each ahead of those inside it, one not there yet
made by JClaw first, empty (`makeMissingPinnedFolders`): bwrap refused a missing bind source even after a `--dir`, and
under `--bind-try` a fenced command renamed the folder bwrap made for the locked path inside and wrote that path afresh
at its name (both measured in the dev image). A locked path is bound read-only, a missing file as `/dev/null` and a missing folder as an empty
read-only tmpfs, since bwrap resolves every bind's source before it makes anything; bwrap leaves each missing one on the
host, empty, where the process could have made it: an empty `.npmrc` in JClaw's working folder's parents, which sets
nothing, a missing `PATH` folder ahead of a server's program, with an empty file of the program's name in it, and a
missing folder uv's `--directory` or `--project` or npm's `--prefix` names, plus the empty cache and settings folders of
a runner never run. `mainFenceLinuxArgv` binds a locked path outside the workspaces, as it does a pin, ahead of the
folders it
empties (`mainFenceServiceMounts`), so each of those is empty whatever the lock binds in it or above it; one in the
workspaces goes after their bind, wherever they lie. A pinned folder is a mount point, so a rename between it
and any other folder fails with `EXDEV`, as across file systems (rename(2); not measured here): `mv` falls back to copy
and delete, while a tool that only renames fails. On macOS a missing `PATH` folder ahead is pinned, so the process
cannot make it: `mkdir` and a rename into place both check `file-write-create` on the folder (measured), so no rule
allows one and refuses the other. The operator kept the lock as built with these costs (JF-799, 2026-12-08): it fails
closed. On Linux an owned folder that only its mode protects and that directly holds a locked link, or a name nothing
holds yet, is sealed (`SealedFolder`, JF-829): bound onto itself read-only, where `chmod` fails with `EROFS`, and each
folder in it bound back writable. The missing name, or its first missing folder where it is deeper, is then `ABSENT`,
since bwrap, which makes a mount's destination with a capability of its own user namespace, left an empty entry even in
a 0555 folder (measured in the dev image). It costs a command the files directly in a sealed folder, which it cannot
write whatever their own mode; JF-829 took that cost, not the operator. bwrap reads its whole mount table again for each
folder it binds, so 300 folders in sealed ones have a command start in 0.7 s and 1000 in 4.8 s (dev image): with more than
300 in all (`MAX_FOLDERS_IN_SEALED`) each command is refused, naming the folder that holds the most. `ProgramLock` pins
what it seals itself. bwrap also looks each path up by name after JClaw read what stands there, so another process could
swap a folder for a link in between. So `LockedMountCheck` goes ahead of the command, inside the sandbox: of every
command confined to a folder, whether a custom agent's, a key-confined one, a coding run or a script (JF-1491), and
behind the fence where it binds a folder above a cookie or what a lock holds. It reads `/proc/self/mountinfo` and starts
nothing, exiting 126, unless each mount bwrap was asked for stands at its path, the lock's with the inode the lock saw, no
other stands but where the host has one too, every mount that is to be read-only is, and every mount but a stand-in leads
where the same path does on the host, by the device and the folder of it that JClaw's own table names. A mount need not
stand where a later one covers it, nor one bwrap leaves out (`-try`) where nothing is at its path. Where a mount leads
takes one line of the table, so no swap can fall inside it: with only the lock's inodes and what is read-only compared, a
loop that swapped a third folder in too had 4 of 12,000
starts read or write what the sandbox protects, through a mount left at that folder's name. On NFS the table names no
folder (seen on NFSv4.2 in a container), so there each path bound onto itself must also have the inode it had when the
arguments were built: a settings file a harness replaces in between has that start refused, and so does a folder on the
way that JClaw may not list. An empty folder that hides one must be a tmpfs on a device the host has
nowhere, since the host's own folder may be a tmpfs too, and so must a `/dev` and a `/proc` of the sandbox's own, since
the host's have the same types; below `/dev` only bwrap's own few device files lead to the host's. A `/proc` has a
device of its own in a PID namespace of its own, which every confined run has or does not start: those of one namespace
shared a device before Linux 5.8 (from the kernel's history, not run on one). A file replaced since it was bound, as a
harness replaces its settings, still leads to its own name, which the kernel then ends in `//deleted`. A file system
mounted on the host during a start has that one command refused, which the refusal says too. Only a `PATH` folder bound
back below an emptied runtime
folder may be a link that shows another folder. JClaw reads its table as bytes and hands it over as a few ASCII
arguments (`tables`): one argument a mount, read as text, had one mount with a name in no UTF-8, or any
non-ASCII one under a JClaw started with no locale, refuse every command, and 9,000 mounts pass the 9000 arguments bwrap
takes (each run in the dev image). The inode is not asked of a locked file the
fence then covers with `/dev/null`, a display's cookie that a server's `-auth` names: that refused every Main Agent
command. JClaw reads the inodes through no link, opening each folder in turn from the first one its user could write, since
a parent swapped for a link during that read had the check pass on the folder the link led to (forced in the dev image);
so such a folder that JClaw may not list, one of the user's own without its read bit, refuses the command, naming it. The
check finds a mount by the path it was asked for at, so `linuxArgv` empties the home folder at its real path: with
`/home` a relative link, bwrap mounted it there and each confined command with a lock was refused. `exec` tells the check's
refusals by their first words and answers `shell_sandbox_disturbed`, which says to send the command again, rather than
what a shell means by 126. JClaw takes `awk`, and `stat` for the inodes, from `/usr/bin` or `/bin`, else from the
first folder on its own `PATH` where its user could replace neither; without one it starts no confined command
(`shell_sandbox_unavailable`). The check's program has an environment of its own
(`env -i`): a file of gawk's variables an earlier command had filled, named by the command's `GAWK_PERSIST_FILE`, had it
pass a writable folder as read-only (gawk 5.2.1). The shell around it runs only special builtins and `/usr/bin/env` by
its path, since bash as `/bin/sh` takes any other builtin's name from a function the command's environment holds. A
variable whose name no shell could set, as `a.b`, does not pass dash or busybox's shell (run in the dev image; bash
passes it). Racing a loop that swaps the folder, a link and a third folder, half the
starts fenced and half confined, 28 of 792 read a hidden file and 37 wrote a read-only one without it; with it none of
24,000 did either, nor of 16,000 with the folder and the link alone, nor of 4,800 as root (dev image, bubblewrap 0.11.1),
nor of 2,400 each on 0.9.0, 0.12.0 and Rocky Linux 8's 0.4.0, which all lost the race without it. Nor did any of 8,000
confined starts, half of them without a lock, write one with the check as it is since JF-1491, nor any of 8,000 more read
a hidden one (dev image). A race has to count
reads as well as writes, and to swap in a third folder: the first one here did neither and passed. It adds 2 to 4 ms at
the median to a start and 3 to 6 while a server is loosened, most of it the three programs it runs (dev image, the higher
ones beside other test runs, 300 to 500 starts each interleaved with a control; a control against itself differed by under
0.1 ms).
Whatever adds a mount after it is built may add only one the check does not
need to know of: a writable one under a writable folder. A second bwrap inside the first would need no check, since the
kernel keeps the first one's mounts read-only, but the AppArmor profile Ubuntu 26.04 installs for bwrap denies every
capability to what bwrap starts (read from the profile), so there no confined command would start. Two
other kinds get no mount on Linux: a link,
which a mount never pins, such as the one `uv tool install` leaves in `~/.local/bin`; and a missing `package.json`,
`node_modules`, `uv.toml`, `pyproject.toml`,
`uv.lock`, `.python-version` or `.venv`, or npm's global program for the package, whose empty stand-in would itself
change what npm or uv does (an empty `package.json` is no JSON, and uv reads an empty `uv.toml` instead of the
`pyproject.toml` beside it and looks no further up), so it is `ABSENT`: refused on macOS, made nowhere on Linux. For
both the operator ruled (JF-797, 2026-12-08) that on Linux the loosened server's own start is refused instead
(`LoosenedServerPrograms.startRefusal`, from `McpServerFence.start`, so the connection and the Test probe alike), the
message reaching the operator as the server's connection error. A start through a link the lock keeps (`mayLock`) in a
folder JClaw's user could write, one it owns at any mode among them, since a command could have repointed the link and
then made the folder read-only (JF-829), is refused, naming the link and where it leads, until the server's command,
arguments or environment, or the script's `#!` line that names the link, name the real path, or the link is replaced by
what it leads to: the operator accepted that a `uv tool install` or Linuxbrew setup stops there until then, and a
runner's settings linked by a dotfile manager, such as `~/.npmrc`, stop the same way. A link the check lets through
cannot move before the start runs it: it sits in a
folder no process of JClaw's user could write, or one the fence keeps read-only or hidden, or inside a folder the lock
binds read-only, and each folder above it a process could rename is pinned; so the start runs the path as configured rather
than the real one, which a program reading its own name, such as a venv's `python`, depends on. On Linux the
operator's save (`ApiMcpServersController`) records in `saved_project_files`, for a loosened STDIO server, which
`ABSENT`-kind paths the lock keeps are there, each with its inode and birth time, and a start finding one the record
lacks, or one whose inode or birth time differs from the record's, is refused, naming it as made after the save; the
operator accepted the record per server and the window between the check and the runner's read. A save takes in only
the files the operator confirmed: one that would add a file to the record, or a file made in place of a recorded one,
or any file where there was none, is refused (409, the files in `paths`) unless its `acceptProjectFiles` names each,
and the Settings page asks the operator
to accept them and sends the save again naming them, so a save made for another reason, such as the list's switch or
a rename, never takes in a file unseen. Switching a server off is never refused and keeps the record. The Main
Agent's save keeps the record too and confirms nothing, or a file its own command made would pass with its next save. A
server with no record, one saved before JF-797, is refused until the operator saves it, failing closed, where its start
looks for a project file the lock keeps, as `npx`, `uvx` and `uv run` do; one whose start looks for none, as `node`
running a script, starts, since no file could appear, and its save records an empty set without asking. The
record is checked before the links, since the save that clears a link's refusal takes in whatever the record lacks. A
fenced command cannot delete a recorded file, bound read-only with its movable folders pinned, but one deleted outside
the fence, as `rm -rf node_modules`, `npm ci` or uv making `.venv` again would, gets no mount while it is gone, and a
fenced command can make it again: hence the birth time, which deleting an entry and making another there always
changes, even where ext4 and overlayfs gave the new entry the old inode, while a write to a file or a new entry in a
folder does not (measured in the dev image on overlayfs, ext4 and tmpfs). Per the ruling, a file made after the save is
new whatever its name, so a project file or folder deleted and made again, by the operator or a runner, or replaced by
a rename, refuses the start once, until the server is saved again. Where the file system keeps no birth time, the JDK
reports the modified time instead (`UnixFileAttributes.creationTime`), so there a write to a recorded file, or a new
entry in a recorded folder such as an install into `node_modules`, refuses the start until the next save too. A fenced
command can set a modified time, so there an entry deleted outside the fence and made again by a fenced command, on the
old inode and with the old modified time, would pass: accepted on 2026-12-08 under the operator's rule of gating only
what is cheap to reach, since ext4, overlayfs and tmpfs all keep a birth time (measured in the dev image) and the route
needs a deletion outside the fence first. A record
not of this shape counts as none. Where JClaw runs as root, which can write the system folders, a link there refuses as well, such as the
`/usr/bin/npx` and `/usr/bin/python3` Debian and Ubuntu packages install (read from the code and the dev image's
layout, not run as root). macOS records nothing and asks nothing, as Seatbelt holds these paths there. In the dev image append, replace, remove, renaming the folder and the pinned one above
it, a hard link, a program planted ahead and a write into a missing cache were refused, a file beside written. While
npm's or uv's files are locked, the process gets package caches of its own in the Main Agent's workspace, and uv's
tools and Pythons there too (`ShellExecTool.fencedRunnerFiles`), or does not start where JClaw refuses that workspace.
A coding run that works in a folder of its own gets them there instead (`CodingRunFolders.runnerFiles`). Its caches, about
200 MB for four npm tool servers, are in `.cache/jclaw-run-<run id>`, and `CodingRunFolders.removeRunCaches` deletes them
once it ends, or at the next start where a restart cut it off (JF-1854). Never point a run's runners at a plain `.cache`
in its folder again: a project may keep its own there, and another run in the same folder may be using it. uv's tools and
Pythons stay in the folder, since the environment uv makes for a project is links to its Python. Every agent tool that writes a path the model picks
refuses a locked path for every agent (`LoosenedServerPrograms.refusesWrite`, `fs_server_program`), letter case ignored
on macOS, where the volume ignores it: the file tool, the documents tool (an append on its path, a write or render on
the name its format settles on),
`WorkspaceFiles.writeAgentFile`, through which web_fetch's and web_scrape's saved pages, a scrape job's pages, an
approved persona edit and the operator's own workspace save go, a scrape job's combined file, generated images, audio
and video, a generated video's bytes at its placeholder, whose name a command has minutes to put a link at and which
the guard resolves through it, and app staging, which also refuses a destination holding one (`refusesReplacing`).
Each of them, a patch's rollback, and the tools writing a file of their own naming (Chrome recordings, terminal QR
images),
opens the file without following a link in its last name (`utils.NoFollowWrite`), so a link a command left there is
not written through, and refuses a file another name shares (`nlink > 1`), as `WorkspacePathGuard.acquireContained`
does, so a hard link a command made to a server's program is not written through either: by path just before the open,
since Java cannot read the link count of an open file, the same window the guard accepts. A link swapped in among the
folders above between the check and the write is not covered. A tool image (an MCP picture, a browser or Chrome
screenshot) is: `ToolImages.write` opens the workspace and its `tool-images` folder each relative to the one above,
never through a link, and makes the file there as new (`SecureDirectoryStream`, JF-847), so a link a command swaps in at
the folder's name is refused rather than written through. Uploads,
voice and WhatsApp media and image attachments take random names, and their copies and moves replace a link rather
than follow it, as a workspace reset replaces a link at a template's name. The costs the operator accepted: the Main
Agent cannot edit a loosened server's script or upgrade the node, uv tool or Python it runs, or install npm packages
into that node's global folder, and its first `npx` or `uvx` of each package downloads again. Left open by that
ruling: code such a program loads from elsewhere, such as a module beside a script, a `.pth` file in the user's
site-packages or a module `python -m` names. The operator ruled on the rest on 2026-12-08 (JF-799). A server whose
command is a shell given a command line (`sh -c`, `bash -lc`, fish's `-C` or `--command`, pwsh's `-Command`, nu's
`--commands`, under `env` or through a link to the shell found where the start would find it) is not loosened, since
the lock reads the shell and not what the line runs: the operator's save that would loosen one, or make a loosened
server's command one, is a 400 telling them to point the server at the program directly
(`LoosenedServerPrograms.commandLineRefusal`); a server loosened so before that keeps starting, and the refusal meets it
at the next save that loosens it or changes how it starts. `LoosenedServerPrograms.SHELLS` says how each shell takes a
command line: bash's, dash's, zsh's and ksh's options as macOS 27.2's shells took them, fish's as fish 4.2.1 did,
pwsh's from its documentation, mksh's and yash's from their manuals, and for nu, elvish, xonsh, osh, ysh, rc and es,
which were not run, any of their command options anywhere among the arguments. bash and dash give each value letter
in a cluster the next word, where zsh, ksh and fish give the first the rest of the cluster: both readings are tried, so
at worst a script is taken for a value and its server refused. env is read as getopt reads it, clusters,
shortened long options and `env` under `env` included, and its `-S` string split as env splits it
(`LoosenedServerPrograms.SplitString`): of 12,000 random strings of quotes, escapes, comments and blanks, each it reads
exactly it split into the words macOS 27.3's env, GNU's 9.7 and uutils 0.10.0's (the dev image's) gave, wherever each
took the string. What it cannot read exactly counts as a command line. That is a `-S` string naming a variable
(`${NAME}`), since its value comes from JClaw's own environment beneath the server's and from env's assignments, `-u`
and `-i`, which macOS 27.2's env and uutils 0.10.0's apply in a different order; one env refuses, or the three read
differently (a backslash ahead of a blank, a newline in a comment, a `-S` inside another); a `-S` that uutils' env leaves
unsplit, running the next word, as in `-iS`, `-vvvS` and a shortened `--split`, or alone splits, as the value of another
option or after a string that named the program, the last not on a `#!` line that macOS's own `/usr/bin/env` or GNU's
env, known by its file's name, starts on macOS, whose kernel parts the words that Linux's hands over as one; an option
word after an assignment, which macOS 27.2's env ran as the program and uutils 0.10.0's read as `-S`; one after a lone
`-`, which GNU's runs and macOS's reads, and a lone `-` after `--`, which macOS's runs and the others read as `-i`; an
option no env here has; and uutils' `-f`, whose file may set `PATH`. Of 40,000 random lists of such words, each read
exactly started the program, arguments, folder and variables read wherever GNU's or uutils' env started one, and macOS's
too but for `--unset`, since it has no long options.
What a script's `#!` line runs is judged as the same words are as the server's command (JF-859): a shell given a command
line, as in `#!/usr/bin/env -S bash -c "…"` or `#!/bin/sh -c`, is refused at those saves, naming the script, and so is a
uv run whose Python no absolute path names (below), as in `#!/usr/bin/env -S uv run --script`.
A script's `#!` line read no better, or one that names no program or names `env` again, is refused at the same saves,
naming the script, whether it is the server's command or an interpreter on the way
(`LoosenedServerPrograms.shebangRefusal`, JF-859): the operator makes the program the server's command or writes the
line without the variable. For a server that starts from such a line already, or from an env command of its own not read
exactly, what the words name as they stand is locked, what a second env runs included. The operator accepted as
open (2026-12-08), under their rule of gating only what is cheap to reach and escalates, the cases that each need their
own server settings or a narrow moment: a shell given a command line, or uv started, by a program other than `env`,
such as `npx -c`, `npm exec --call`, `uv run sh -c`, `uvx --from pkg bash -c`, `nice`, `nohup`, `timeout` or `busybox
sh`, where the lock reads that program and the shell, not the line. A process an agent's commands left running started
behind a sandbox that did not lock what a later save does, so it could still change it: a save that loosens a server, or
changes how a loosened one starts (`McpServerFence.loosens`), is a 409 naming each such process with the agent whose
commands left it, the Main Agent's first, while one runs (`McpServerFence.runningProcessesRefusal`), for the operator to
stop it under Settings > Shell Execution first. They are the processes `BackgroundProcesses` lists for every root
agent's workspace, a subagent working in its root's, each holding an exec output file on descriptor 4: the Main Agent's
fenced commands, its commands under `shell.sandbox` and a custom agent's all take the lock (JF-731, JF-791), and on macOS
the last two also write the shared temp folders, so a lock outside their workspace binds them too. A tmux server a
command started is one, since tmux 3.6 kept the descriptor while the session's own program did not (measured in the dev
image), and that program is the server's child, which Stop ends with it. A process that closed the
descriptor, or whose output file a command deleted, is not found, as anywhere that listing is used, which the operator
accepted as open. On macOS the
holders come from lsof, and where lsof does not start or outlasts its 10 s the save is refused as well, since the
listing may have missed one (`BackgroundProcesses.listWhole`); Linux reads `/proc`, which always answers. Not counted, and
accepted as open: a stdio server the operator has not loosened, started behind the fence before the save, and a
foreground command still running, each of which holds the lock it started with, and a process started between the
count and the save. A server loosened with a shell command line, as a uv run that leaves its Python to uv, or
through a script whose `#!` line is refused, before these refusals keeps starting until a save loosens it or changes how
it starts, also accepted. On Linux JF-797's refusals of a start still apply to it, to what a script's `#!` line names
(JF-859) and to what an env the server's command is starts (JF-1483), refused at a save or not. So a server an earlier
release loosened can stop at its next start: where the program env runs, a file the line names or one a runner reads
goes through a link a fenced process could repoint, such as a venv's `bin/python`, Linuxbrew's `bin/node`, a `mise`
shim, a `current` folder or a linked `~/.npmrc`, until the real path is named or the link replaced, which no save does.
A venv's `python` needs the second, and its refusal names the copy to make: run by its real path it found none of the
venv's packages, where a copy of that file in the link's place did, as did a venv made with `--copies` (measured on Linux
with Python 3.14.4's venv and with uv 0.14.0's, on the system's Python and on uv's 3.13.18). A program in the venv's own
`bin`, such as an installed server's, starts as it is, since the lock then holds the whole venv, unless the venv is on
uv's own Python, which it reaches through a link in uv's data. It can stop too where env or the line runs npm's or uv's
runner, or the command is one under a link of another name, and the server has no record, or one that lacks a project
file already there, until the operator saves it. An env in front changes nothing there: on made-up nvm, fnm, asdf, mise,
Volta, Linuxbrew and pyenv layouts,
and in the dev image's own system folders, a start was refused where the same words without it were, and nowhere
else. A folder uv's `--directory` or `--project` or npm's `--prefix` names, or `UV_WORKING_DIRECTORY`, `UV_PROJECT` or
npm's `-C` (which the options override, measured with uv 0.9.9 and npm 12.2.1), that is not there yet is locked whole
as a missing folder (`namedFolders`); npx's `-C` and `--prefix` count only ahead of its package, since npx hands the
package every word after it, where `npm exec` reads them as its own (measured with npm 12.2.1). Where an option ahead
of the package is one `npxOwnArgs` does not know, or a value option is followed by a word starting with `-`, every
word is read instead, since npx's `npx-cli.js` then gives the option the next word unless npm's own definitions call
it a switch. On Linux bwrap leaves such a missing folder on the host, empty,
which the operator accepted; one that is there keeps the lock on each
project file in it. Accepted as open: a program a runner other than npm's and uv's starts (`pnpm dlx`,
`bunx`, `pipx run`), whose cache and settings are added once such a server is used; and a file a free-form argument
names that is not there yet, since no rule tells which arguments name files. uv picks its Python from each `PATH`
folder, where uv 0.9.9 took versioned names such as `python3.13` from a folder ahead of its `python3` (measured with a
link put ahead on `PATH`), and from its own data. So the operator ruled that a uv run
(`uvx`, `uv tool run` or `uv run`, found as the command-line refusal finds a shell, `env` included, and told apart, by
the lock on uv's own files too (`uvRunner`), by the file the command leads to, since uv 0.9.9's `uv` run through a
link named `uvx` acted as `uv`, else by the name it is called by, on which a shim such as mise's dispatches) is
loosened only where an absolute path names its Python: the save is a 400 telling the operator to name it with `--python`
(`LoosenedServerPrograms.uvPythonRefusal`), and that path is locked as the server's program is, for a folder its
`bin/python3` and `bin/python`, which uv 0.9.9 ran from it. A version, a name, a relative path, an empty value and no
request are refused; the `python3` and `python` locks in the folders ahead stay. uv's options are read as the clap
of uv 0.9.9 (this Mac's) and 0.13.7 (the dev image's) read them, from each mode's `--help` in both, which gave every
option one shape, and the hidden options both took (`UV_VALUE_OPTIONS`, `UV_SWITCHES`): `--python X`, `--python=X`,
`-p X`, `-pX`, `-p=X` and `-p` ending a cluster such as `-qpX` named it, and a shortened `--pyth` and a second request
were refused, in both. With uv 0.9.9, a request after the program uv runs was that program's, `--python` outweighed
`UV_PYTHON`, either outweighed `VIRTUAL_ENV` and uv's managed-Python preference, and a `UV_PYTHON` in a `--env-file`
did not change uv's pick. `UV_PYTHON` counts only where no `env` stands in
front, whose assignments, `-u` and `-i` may change it. An option ahead of the request that those tables do not know
refuses the save as well, naming it, since past it uv's own words cannot be told from its program's; the modes are read
as one, since clap refused another mode's option. Outside this lock by a setting of its
own: ACP coding-harness runs that `subagent.acp.sandbox` confines, whose write root is their own folder. A coding run
behind the coding-run fence is locked as the Main Agent's commands are (JF-1241). The Main Agent's commands under
`shell.sandbox` and a custom agent's write only their workspace, where a server's script may sit, so they get the lock
too (JF-791): `ShellExecTool` passes `LoosenedServerPrograms.current()` to `wrapKeyConfinedShell` and
`wrapCustomAgentShell`. On macOS their profile takes every locked path and pinned folder after its write grants, the
fence's rules, since besides the workspace they write the shared temp folders. On Linux the workspace is the one folder
they write on the host, so `HarnessSandbox.confinedLinuxLock` keeps what lies inside it, the workspace itself too, but
leaves out of the pinned folders the workspace, a mount point already, and out of both a path at, in or holding a hidden
folder there, which a bind from the host would show, and a path in a read-only allowance, such as a custom agent's
built-in skills; each pinned folder is bound onto itself right after the workspace's bind, made first where missing,
and each path bound read-only after the hidden folders, by its shape as on the fence. A sealed folder is bound read-only
in its pin's place, the workspace itself too when it is one. A locked path that is the
workspace, the installation of a server whose command is `<workspace>/bin/x`, stays locked on both hosts, so the
agent's commands cannot open their own output file in `.exec` and each fails (JF-1332). A custom agent's `skills/` pin
goes ahead of a program pin inside it (`pinSkillsFolder`), which a later bind of `skills/` would hide. On macOS 27.3,
and in the arm64 dev image (bubblewrap 0.11.1, uid 1000, the shipped `seccomp-bwrap.json`), a confined command could
then neither append to, replace, remove nor hard-link a loosened server's script in its workspace, nor rename the
script's folder, and it wrote a file beside it; a missing folder above a locked path there left it starting, and it
could neither move that folder nor make it, which on Linux the wrap had made.
`LoosenedServerProgramsTest` pins the paths found, the fence's filter, the profiles and the argvs;
`LockedMountCheckTest` what the check makes of a mount table, on any host; `SandboxMountSwapTest` which commands start
behind the check and, on Linux, that a real one does not start once a folder its sandbox binds leads elsewhere, with a
lock and without, nor one behind the fence once the folder above a cookie does, and that a link at a built-in skill's name
opens nothing (JF-1491); and
`LoosenedServerProgramLockTest` probes real
runs on the host, each of which failed before JF-731, for a confined run before JF-791, or for an owned folder at mode
0555 or a folder swapped for a link before JF-829.
`ApiMcpServersControllerTest` pins JF-799's three refusals of a save and JF-859's of a script's `#!` line, each of which
failed before it, a tmux server's on a host with tmux, and the refusal naming a custom agent's process, which failed
before JF-791.
The server's fence fails closed: where no sandbox starts, the server does not start, and its error says why.
`McpServerFenceTest` pins the profile and the argv with a listed file and with `mayOpenApps`, and probes a real run
on the host; `SandboxLocalServiceTest.onMacOnlyAStdioServerTheOperatorLetsOpenAppsHasLaunchServicesStartAnApp` has a real server
open a throwaway app by name, file and URL, with an unfenced control, and a server without the switch open none.

**A script runs in a sandbox of its own (JF-380).** `tools.ScriptProcess.start` is the one place a script's
interpreter is started, and it always goes through `HarnessSandbox.wrapScript`: for every agent, `main` included,
whatever `shell.sandbox` and `shell.sandbox.network` say, because a script reaches the world only through JClaw's tools.
Its environment is `HOME` and `TMPDIR`, both its scratch folder, and nothing of JClaw's.

- **macOS** — `scriptMacosProfile`: `(deny network*)`; every write denied but the scratch folder's and the data of
  `/dev/null` (JF-597), the shared temp folders and the rest of `/dev` included; the home folder hidden but for the scratch folder and the interpreter folder (the
  interpreter's own version folder); JClaw's hidden folders denied after that, and the interpreter folder beneath
  `data/` reopened for reading only, then the `$HOME` secrets; `(deny lsopen)` and the custom agent's signal rule
  last. The custom agent's socket and JVM-attach rules are left out: the network deny refuses every socket, and the
  run writes nowhere a socket could be moved from. `HarnessSandboxTest.scriptMacosProfileReadsOnlyItsInterpreterFolderUnderData`
  pins the text.
- **Linux** — `scriptLinuxArgv`: a custom agent's argv, with its user namespace, PID namespace, session and runtime
  folders (no resolver file or `PATH` folder is bound back), plus `--unshare-net`; the scratch folder is the one
  read-write bind and the interpreter folder a read-only bind after `data/`'s tmpfs. Its `/tmp`, `$HOME` and hidden
  folders are empty tmpfs mounts of the run's own. Of a Linux run only its `/dev` was measured (below):
  `HarnessSandboxTest.scriptLinuxArgvHasNoNetworkAndBindsTheInterpreterFolderAfterDataIsHidden` pins the argv.
- `HarnessSandbox.scriptFolderRejection` refuses a scratch or interpreter folder that holds the home folder, one of
  JClaw's hidden folders or a `$HOME` secret folder, or lies in a secret folder: on Linux a bind after the `$HOME`
  tmpfs brings back everything under it. A refused folder, like a host where no sandbox starts, makes `wrapScript`
  throw `SandboxUnavailableException`, and nothing is started. There is no fallback.
- Measured on macOS 27 (`ScriptSandboxTest`, with a Node binary on disk copied into a version folder under
  `data/`): the script reads its own interpreter and nothing beside it in `data/`, nor `certs/`, `logs/`, the home
  folder or `~/.ssh` (EPERM); it writes to its scratch folder and not to the home folder, `/private/tmp`, the temp
  folder beside its scratch folder or its interpreter folder (EPERM); a loopback connection fails with EPERM and the
  Mac's own `.local` name with ENOTFOUND. `localhost` still resolves inside (measured by hand); the same network rule
  refuses a connection to it.
- Writes to `/dev` (JF-597, measured on macOS 27 with the driver's Node 26.13.1 and `/bin/sh`): a shell's `2>/dev/null`
  and a Node child with `stdio: 'ignore'` open `/dev/null` for writing, and failed with EPERM before the profile gave its
  data back; `(allow file-write* …)` would also have let the run `touch` it. Node opens neither `/dev/null` nor `/dev/tty`
  at start. Every process tries `/dev/dtracehelper` and `/bin/sh` tries `/dev/tty`, and both run on when refused (found
  with a deny rule that kills the process, `(with send-signal SIGKILL)`). `/dev/zero`, `/dev/tty`, `/dev/stdout`,
  `/dev/stderr` and `/dev/fd/N` stay refused, so a script writes to its streams directly (`>&2`). On Linux bwrap's
  `--dev` already gives `/dev/null`, `/dev/zero` and `/dev/stdout`: measured with `scriptLinuxArgv`'s flags by hand, in
  a throwaway container of the published image, with `/bin/sh` and Node 26.13.0.

**Every sandbox but a script's takes the secrets proxy's trust folder read-only (JF-324).** A command holding a
skill secret is pointed at two files in the temp folder, `SecretProxy.trustFolder()`. A Linux sandbox replaces
`/tmp` with an empty one, where they would be missing and every HTTPS call would fail its certificate check, and a
macOS sandbox may write the shared temp folders, where a command could remove or replace what other commands trust. So
`HarnessSandbox.withTrustFolder` adds the folder to the allowances, which Linux binds read-only after its temp folder
(`HarnessSandboxTest.aLinuxSandboxBindsAnAllowanceAfterItsOwnTempFolder`), `macTrustFolderReadOnly` ends a macOS
profile with a write deny, and `MainFence.current` lists it with the program files. Measured in the dev image
(bubblewrap 0.11.1): with the allowance the file reads and `rm` fails with "Read-only file system"; without it the
file is absent. The system's temp cleaner may remove the two files under a running JClaw (3 days on macOS, 10 with
systemd-tmpfiles, from their settings; not seen happening), so `SecretsCa.ensureFiles` gives them new times whenever a
command is given a secret, and `jobs.OwnAttachSocketFreshnessJob` every hour for a command still running (JF-1781). What
is missing or changed is written again at the same path, which a running command holds; only one in a Linux sandbox with
its own `/tmp` misses it once the folder itself was removed, since its bind keeps the old folder (measured with
bubblewrap in the dev image). A folder or link JClaw did not make at that path, told by its inode and creation time, is
left alone: the files go in a new folder, and a warning in the log names both.

**A custom agent's shell cannot attach to a JVM outside it (JF-290).** An attached client can load
code into a JVM or dump its heap, and JClaw's own holds the internal bearer token. HotSpot's attach
handshake has two steps: SIGQUIT makes the JVM look for a trigger file (`.attach_pid<pid>`, in its
working directory or its temp directory) and start a listener, and the client then connects to the
listener's socket, `.java_pid<pid>` in that temp directory. Both are refused, for every JVM outside the run. A run
either key confines refuses both for every JVM outside it too, but still attaches to a JVM it starts, which on macOS
binds in a folder of the run's own (JF-682, JF-695, below;
`HarnessSandboxTest.macKeyConfinedRunsEndWithTheSocketSignalAndOwnAttachDeniesAndACustomAgentsKeepsItsOwn`).

- **macOS** — `customAgentMacosProfile` ends the profile with two denies, last so that no grant
  outranks them. `(deny signal (require-not (target same-sandbox)))`: SIGQUIT, like every other
  signal since JF-303 (below), reaches only the run's own processes.
  `(deny network-outbound file-write* file-link (regex #"/\.java_pid[^/]*$"))`: the socket takes no
  connection, and no rename, unlink or hard link that
  would give it a name the rule misses (measured: a symlink, a case variant and a `/.vol` path all
  resolve to the same name and are refused). The temp directory stays writable, as `TMPDIR` needs.
  The rule goes by name, not owner, so a JVM started inside the sandbox cannot be attached to
  either: `jcmd` against it gives up after its ten seconds (measured), and a Java agent that
  attaches to its own JVM, instead of being passed with `-javaagent`, goes through the same socket.
- **Linux** — no rule is needed for the files: HotSpot uses `/tmp` whatever `TMPDIR` says, the
  sandbox has a `/tmp` of its own, and JClaw's working directory is under the read-only root. What
  is left is `/proc/<pid>/cwd` and `/proc/<pid>/root`, which lead to both, and which the kernel
  refuses across a user namespace. A bwrap that is not setuid always makes one; a setuid bwrap makes
  none unless asked, so `inOwnUserNamespace` adds `--unshare-user` to a custom agent's argv when
  `linuxArgv` has not (measured with a setuid bwrap: the flag is what makes the attempt fail). The
  non-root readiness probe does not carry the flag, so on a setuid bwrap whose kernel makes no user
  namespace that probe would pass; the namespace probe that follows it (JF-303, below) does carry it,
  so the run is refused with bwrap's own line (an inference, not measured). A JVM inside the sandbox can still be attached to from inside it
  (measured). A SIGQUIT from the sandbox finds no JVM outside it either, since JF-303 put the run
  in a PID namespace and a session of its own (below).

**A custom agent's shell signals no process outside its run (JF-303).** A `kill` from a custom
agent's `exec` used to stop a process of the operator's (measured with throwaway processes on macOS
and in both container images), and JClaw runs as that same user. Now a signal reaches only the
processes of the run that sends it. Each run
is a sandbox of its own, so it does not reach what an earlier run of the same agent left in the
background either: `exec` stops that for the agent, from the JVM. Since JF-682 a run under either key
takes the same rules, and only `main`'s fence and those built on it signal as before
(`SandboxSignalTest.mainsFencedExecStillSignalsAProcessOutsideItButNotUnderTheKey`,
`SandboxSignalTest.aCodingRunCannotSignalAProcessOutsideItButStillSignalsItsOwn`,
`HarnessSandboxTest.linuxAConfinedRunsArgvIsInItsOwnPidNamespaceAndSession`).

- **macOS** — `(deny signal (require-not (target same-sandbox)))`, where `same-sandbox` is one
  `sandbox-exec` launch. Measured on 27.0.1 with throwaway `sleep` processes: each of signal 0, HUP,
  INT, QUIT, KILL, USR1, TERM, STOP and CONT fails with `Operation not permitted` at a process started
  outside, at a process group outside, and at a process an earlier launch of the same profile left
  running; inside one launch a child, a grandchild and the run's own shell still take a signal. Under
  the rule it replaces, `kill` succeeded for every one of those but QUIT. A signal to the caller's
  own process group, which is the one JClaw started the run in, is checked member by member: TERM and
  KILL ended the run's shell and left a throwaway launcher and the `sleep` beside it running, where
  under the old rule both died (measured). launchd needs no rule:
  `launchctl kill`, `stop`, `kickstart -k`, `bootout` and `remove` against a throwaway job outside all
  came back `Not privileged` or `Operation not permitted` from inside a profile of `(allow default)`
  plus this rule, and the same `kill` outside ended the job.
- **Linux** — bwrap has no rule for a signal's target, so the run gets a PID namespace
  (`--unshare-pid`, `HarnessSandbox.LinuxPids`): a process outside has no pid there and `kill`
  answers `No such process`. A PID namespace does not bound a process group, though, and JClaw starts
  the run, so the run is born into JClaw's group: under `--unshare-pid` alone a signal to the caller's
  own group (`kill 0`, TERM and KILL, from the command and from a background job of it) ended a
  throwaway launcher and the `sleep` beside it along with the run (measured in the runtime image as
  root and in the dev image as uid 1000, there with `/proc` unmasked too). So the run also gets a
  session of its own (`--new-session`, bwrap's `setsid`), whose process groups hold only the run: the
  same signals then end the run's shell and nothing outside it, a job of the run still takes a signal,
  a background command still outlives the call, and the stop from outside finds and ends it as before
  (measured in the same containers, and in the dev image with JClaw's compiled `HarnessSandbox`
  building the argv, as root and as uid 1000, both `/proc` shapes;
  `SandboxSignalTest.aSignalToTheRunsOwnProcessGroupReachesNothingOutsideTheRun`). The run then has no
  controlling terminal: where its launcher has one, opening `/dev/tty` inside fails with `No such
  device or address`, and without the flag it opened (measured in the dev image). A Ctrl-C in a
  terminal JClaw was started from goes to JClaw's process group, so it no longer reaches such a run
  (an inference, not measured); `jclaw.sh` stops JClaw by pid, which never reached one. The run's
  `--proc /proc` is the PID namespace's own procfs, where the kernel mounts one. In Docker it does not: the runtime mounts over parts of `/proc`, and the kernel then
  refuses a new procfs to a user namespace (`Can't mount proc on /newroot/proc: Operation not
  permitted`, under `seccomp-bwrap.json`, as root and as uid 1000). So `confinedRunPids` starts
  `pidNamespaceProbe` (the readiness probe with `--unshare-user`, `--unshare-pid` and `--new-session`) with `--proc /proc`, and where that fails, without it, keeping the `/proc` the
  root bind brings (`LinuxPids.OWN_UNDER_OUTER_PROC`, logged once). A success is kept for the JVM's
  life; where neither starts, the run is refused with `shell_sandbox_unavailable`, never started in
  JClaw's own namespace. What the kept `/proc` costs, measured in both images: it is read-only and
  lists the processes outside by pids that mean nothing inside, so `ps` fails (`fatal library error,
  lookup self`), `pgrep` prints those pids and `pkill` signals nothing of the run's own, and
  `/proc/<pid>` of the run's own child does not exist. `/proc/self` still resolves, shell process
  substitution works, a JVM, node and python3 start, and the JVM starts and stops a child; its
  `ProcessHandle.info()` is empty and `allProcesses()` lists the processes outside. Naming them
  gives no way to signal them: `pidfd_send_signal` on an open `/proc/<pid>` directory fails with
  `Invalid argument`, the kernel's refusal of a signal from a PID namespace to its ancestor, and
  `pidfd_open` finds no such process (measured with python3, where both land under the argv
  without the namespace). With a procfs of its own (measured in the same images started with
  `systempaths=unconfined`, standing in for a host that is not a container) all of that is
  consistent and `ps` lists only the run. Both shapes were also built and started by JClaw's own
  compiled `HarnessSandbox` in the dev image, as root and as uid 1000, and the build host runs
  the Linux run tests too; `HarnessSandboxTest` pins the argv on every host.
- **Stopping across runs** — `exec` takes `"stop": <pid>` in place of a command
  (`ShellExecTool.stopBackground`) and calls `BackgroundProcesses.stop`, which already tracked what
  each agent's commands left running: the processes holding, on descriptor 4, an output file `exec`
  itself made in that agent's workspace. `POST /api/processes/{pid}/stop` goes the same way. A pid
  that is not among the calling agent's holders is answered as a pid that names nothing, whether it
  is another agent's process, one JClaw never started or none at all, and the refusal lists the pids
  the agent can stop (`ExecStopBackgroundTest`). The pid is the one the earlier result named, as
  JClaw sees it: on Linux `$!` inside the run is the namespace's own number. From outside, the
  namespace's processes are ordinary ones: `BackgroundProcesses.pidsHolding` found the background
  process of a PID-namespace run and `terminate` ended it, after which bwrap's own init exited
  (measured with the compiled classes, both shapes). A foreground command killed on timeout or by a
  stopped turn is ended the same way: TERM to the tree took the command, its shell, bwrap and that
  init (measured from a shell). The run's pipe still closes within milliseconds of a foreground
  command's exit, so the one-second grace that tells a command that left something running is
  unchanged (measured over 30 runs a shape). The tracker's limit is the stop's limit: a process that
  closes the descriptors it inherited is in no list, and since no later run can signal it either,
  only the operator or `main` stops it. Before JF-303 a later `kill` did.
- **`--die-with-parent` is not used.** Under the PID namespace it ends a background command the
  moment the call returns, because the namespace's init then dies with the outer bwrap, which exits
  with the shell (measured: `background` left nothing running). Without the namespace the flag
  changes nothing for the processes the shell started (measured: a foreground and a background
  `sleep` both survived the launcher's SIGKILL, with the flag as without it). And `exec` promises
  the opposite: a background process outlives the call and a restart, is found again after one, and
  ends on its lifetime, with its conversation or agent, or on a stop.

**A custom agent's shell reaches no local service outside it through a socket file (JF-302).** The
sandbox bounds files, and a service that runs unconfined as the operator acts outside it for whoever
connects: a container runtime starts a container with any host folder mounted, which undoes the file
confinement. So while `shell.sandbox.network` is `allow`, a socket file takes a custom agent's connection
only in its workspace and in its own temp folder on macOS, and on Linux the folders where services keep
their sockets are empty for it. The macOS rule refuses every socket but a few instead of
naming the known ones: on the Mac it was measured on, the shared temp folder alone held the control
sockets of several other programs, none of them a container runtime, which no list would have named.
A run either key confines follows the operator's ruling instead, which gives it no socket of its own workspace
(JF-682, below).

- **macOS** — `customAgentMacosProfile` adds `(deny network-outbound (remote unix-socket))`, then an
  allow for the workspace, for the run's own temp folder and for `/private/var/run/mDNSResponder`, which
  name resolution goes through (measured: without that allow `curl` resolves no host;
  `SandboxLocalServiceTest.onMacANameStillResolvesInsideTheSandbox`). Docker Desktop's socket is under
  `$HOME`, with `/var/run/docker.sock` a link to it (seen here). Colima's is under `$HOME` too, and a
  Podman machine's is under `$HOME` or, in newer versions, in the temp folder, which macOS shares between
  every program the user runs (their documentation's paths: neither is installed here). So the run gets a
  temp folder of its own, `HarnessSandbox.customAgentTempDir`: `jclaw-<hash of the write root>` in `java.io.tmpdir`,
  made by the wrap, named in the profile by its path with the folders above it resolved and in the run's
  environment by `TMPDIR`
  (set by the wrap after the model's `env`, so a `TMPDIR` the model passes changes nothing). The
  name is short because a socket path holds 103 bytes. A tool that keeps a socket beside its temp files
  still reaches it (measured with Python's `multiprocessing.Manager`: it works under that `TMPDIR` and
  fails with `Operation not permitted` in the shared folder). A tool that puts its socket in `/tmp` by a
  fixed name does not, and needs a path in the workspace or a TCP port. Files in the shared temp folders
  stay writable, and JClaw never empties the run's folder. Under
  `network=deny` the socket rules are left out: `(deny network*)` already refuses every socket, and an
  allow after it would reopen the workspace's
  (`HarnessSandboxTest.macProfileForACustomAgentUnderNetworkDenyReopensNoSocket`).

  The socket rules go by path, and the run writes to the shared temp folders (`/private/tmp` and
  `/private/var/folders`), so two more rules hold them up. A socket in a shared temp folder, or the folder
  that holds it, renamed under the workspace or the run's temp folder takes the connection at its new path
  (measured without the rule: `mv` of the socket, `mv` of its folder, and `renameatx_np` with `RENAME_SWAP`,
  each answered). `sharedTempStaysInPlace` adds
  `(deny file-write-unlink (require-all (vnode-type DIRECTORY SOCKET) …))` for the two shared folders,
  leaving out what is inside the workspace and the run's temp folder. Seatbelt has one operation for
  rename and removal, so the run cannot remove or rename a folder it made in a shared temp folder either:
  `rm -rf "$(mktemp -d)"` empties the folder, leaves it and exits 1, because macOS `mktemp` uses the shared
  folder unless its template names `$TMPDIR`. Files there, and everything under `TMPDIR` and the workspace,
  still come and go (`SandboxLocalServiceTest.onMacFilesInASharedTempFolderAndFoldersOfTheRunsOwnStillComeAndGo`).
  The workspace is left out by the path JClaw spells it with, so one reached through a link inside a shared
  temp folder (`/tmp/…`) is not. A hard link from a shared folder into the workspace or the run's temp
  folder needs no rule: Seatbelt refuses it under this profile (measured). The rule is there under
  `network=deny` too, so a socket moved then is not waiting when the network is allowed again
  (`onMacACustomAgentCannotMoveOrLinkASocketOutOfTheSharedTempFolder`). The second: the run's temp folder
  sits in a folder every run writes to, so a link can stand at its name, and a profile built from the
  resolved path would open the sockets of whatever folder the link leads to (measured with such a profile:
  the run removed its temp folder, left a link to a folder under `$HOME`, and its next connection to a
  socket there was answered).
  So the profile names the folder by its parent's real path plus its own name, never resolving the name;
  the wrap replaces whatever is there that is not a folder; and `(deny file-write-unlink (literal …))`
  keeps the run from removing or renaming the folder itself
  (`onMacALinkAtTheRunsTempFolderNameOpensNoSocketBehindIt`, `onMacACustomAgentCannotRemoveOrRenameItsOwnTempFolder`).
- **Linux** — a socket is a file, and the `$HOME` and `/tmp` tmpfs already hid Docker Desktop's, Colima's
  and everything in `/tmp`. The root bind left `/run` visible (and `/var/run` where that is a directory
  of its own): Docker's and Podman's sockets, the rootless ones under `/run/user/<uid>`, the session and
  system D-Bus, the systemd user instance. `HarnessSandbox.linuxOwnRuntime` puts a tmpfs over each,
  between `--proc /proc` and the `$HOME` tmpfs, and binds back read-only what a command needs from under
  it: the file `/etc/resolv.conf` points at, which systemd-resolved and NetworkManager keep there
  (measured: with `/run` hidden and that file not bound back, no name resolves), and the folders of
  JClaw's own `PATH` under `/run`, where NixOS keeps its programs (measured with a stand-in folder and a
  linked one, not on NixOS). The file is bound, never its folder, so a socket beside it stays out. A run
  that outlives a change of DNS servers keeps reading the file it started with, and a host that looks up
  names or accounts through a daemon socket under `/run` (nscd, nslcd) loses that lookup inside the
  sandbox (both inferences, not measured). A socket file anywhere else on the root stays reachable, under
  `network=deny` as well: see the table. The Linux run tests skip where bwrap cannot start, though the build
  host runs them, and `HarnessSandboxTest` pins the argv on every host and the argv itself was run in
  throwaway containers.

The other local-service channels, each measured from inside a custom agent's sandbox with the same
attempt outside it as the control. macOS is 27.0.1; Linux is the two container images, bwrap 0.11.1, as
root and as uid 1000, with throwaway servers in place of every real service.

| Channel | Before | Now, and why |
| --- | --- | --- |
| A container runtime's control socket (macOS, Linux) | answered | Refused by the rules above: `SandboxLocalServiceTest.aCustomAgentCannotConnectToASocketWhereAContainerRuntimeKeepsIts`. |
| The operator's ssh-agent (macOS) | answered `ssh-add -l` | Refused by the socket rule (`Error connecting to agent: Operation not permitted`). It signs with the operator's keys for any caller, and `~/.ssh` was already denied. |
| A socket in a shared temp folder, moved under the workspace or the run's temp folder (macOS) | answered at its new path, for a throwaway server in `/private/tmp` and one in the user's temp folder | Refused: the socket and its folder stay where they are, at the cost described above. A Podman machine's API socket is in the user's temp folder (its documentation's path). The ssh-agent's is under `/var/run` here, where the run writes nothing; earlier macOS versions kept it in a folder under `/private/tmp` (an inference, not seen here). |
| A socket file elsewhere on the root (Linux) | answered | Kept: bwrap decides what is mounted, not what is connected to, and hiding more of the root one folder at a time would be a list of known services. A throwaway server under `/var/lib`, `/srv` and `/opt` answered, with `--unshare-net` too, while the one at `/run/docker.sock` did not (measured in one container image, as root). LXD and Incus keep their control sockets under `/var/lib` or `/var/snap` (their documentation's paths, not installed here), and only a member of their group may connect. |
| LaunchServices, `open` (macOS) | started a throwaway app outside the sandbox, which wrote where the sandbox cannot, whether asked for by name, by a file of its type or by a URL of its scheme | Closed with `(deny lsopen)`: `open` of each fails with error -54 and starts nothing (`onMacACustomAgentCannotHaveLaunchServicesStartAnApp`). A run either key confines carries the same rule (JF-695, below), and so does the Main Agent's fence (JF-697). |
| A screen session started outside (macOS) | ran the command a client sent it, outside the sandbox: it wrote in the home folder, which the run cannot (measured on 27.2.1 against the custom agent's profile and against `keyConfinedMacosProfile`) | Closed (JF-712): screen keeps its sessions' named pipes in `$TMPDIR/.screen`, a shared temp folder the run may write, and they are FIFOs, which the socket rules do not cover. So `customAgentMacosProfile` refuses screen's folders as the Main Agent's fence does (JF-697), with `HarnessSandbox.MAC_DENY_SCREEN_FOLDERS`, before `(deny lsopen)`: no read, write, link or connection in `/private/tmp/screens` nor in any folder named `.screen`. Its own `TMPDIR` is a folder of its own, so the command names the shared one (`env TMPDIR=… screen -S <name> -X screen …`); the client now gets `Cannot access $TMPDIR/.screen: Operation not permitted` and the session writes nothing, where with no sandbox it wrote in the home folder (`SandboxLocalServiceTest.onMacACustomAgentCannotHaveAScreenSessionStartedOutsideRunACommand`). Nothing is lost: a screen session cannot start inside any Seatbelt profile, so the run has none of its own there; a folder of the run's own named `.screen` is refused too. tmux's folder needs no rule here, since its server listens on a socket, which the socket rules refuse (an inference: tmux is not installed on the Mac measured, JF-708). |
| launchd job submission, `launchctl submit`, `bootstrap`, `load` (macOS) | refused | Kept as it is, no rule: launchd refuses a sandboxed caller, under `(allow default)` alone too. Outside, all three ran a throwaway job; inside, none did (`Bootstrap failed: 5: Input/output error`), and `launchctl setenv` is `Not privileged`. |
| Apple Events, `osascript` (macOS) | refused | Kept as it is, no rule: a `quit` sent to a throwaway applet outside came back `-10004` and the applet kept running, under `(allow default)` alone too; outside the sandbox it quit. Open Documents, and a read sent to Finder with the operator's consent given, came back the same from the Main Agent's fence (JF-708), where an event that needs consent waited on the operator's prompt. So the Main Agent's fence refuses every Apple Event, `(deny appleevent-send)`, and each fails at once with `-600` (JF-708, above); a custom agent's run has no such rule. |
| The session D-Bus at `/run/user/<uid>/bus` (Linux) | a throwaway server at that path answered, and saw the operator's uid as its peer | Absent, with the rest of `/run`: the system bus and the systemd user instance go the same way. Measured with a stand-in, because neither image has a D-Bus daemon; that a real bus admits a peer by that uid is an inference. |
| An abstract socket (Linux) | answered | Kept: it belongs to the network namespace, which the run shares for its outbound connections, so only `shell.sandbox.network=deny` cuts it. An X server listens on one, and so does a session bus started by `dbus-launch` (an inference, not measured with either). |
| A service on a loopback TCP port (macOS, Linux) | answered | Kept: the network is allowed, and a local port is part of it. `shell.sandbox.network=deny` closes it. |
| The preferences daemon, `defaults` (macOS) | a write to a throwaway domain inside was read back outside | Kept, and not closed here: it is a Mach service, not a socket, and denying one takes its own measurement of which tools stop working. The keychain service is the same case: it answered a lookup for an item that does not exist, and reading a real item was not measured. The clipboard was empty, so it was not measured. |

**A run under either key reaches neither JClaw's JVM nor a socket its harness did not declare (JF-682), and on macOS
neither another JVM nor an app LaunchServices starts (JF-695).** A coding
run under `subagent.acp.sandbox` and `main`'s `exec` under `shell.sandbox` kept the base profile, where `jcmd
<JClaw's pid> VM.version` answered from inside (measured on macOS 27.2.1 for both): an attached client reads from
JClaw's memory what the hidden folders hide. And a local service that runs unconfined as the operator acts outside
the sandbox for whoever connects. The operator's ruling for Unix sockets: denied, but for the ones a harness declares
through `HarnessAdapter#sandboxAllowances` (such as the ssh-agent's, for a `git push`); `main`'s confined shell gets
none. The diarization and audio ffmpeg runs go through the same wrap and get the same rules.

- **macOS** — `keyConfinedMacosProfile`: the base profile, then, unless the network is denied,
  `(deny network-outbound (remote unix-socket))` with allows for mDNSResponder's socket, for the attach sockets of the
  JVMs the run starts (below) and for each socket the harness declares, then screen's folders refused as a custom
  agent's run refuses them (JF-712, the table above), `(deny lsopen)`,
  `(deny signal (require-not (target same-sandbox)))` and the attach deny keyed to JClaw's pid that the Main Agent's
  fence ends with, last so no grant outranks them. A declared socket is an allowance that is a Unix socket as the run
  starts (`HarnessSandbox.declaredSockets`), named by its real path. No adapter declares one today (Claude Code's
  and Pi's allowances are folders and a file), so a coding run reaches no socket outside but name resolution's and
  its own JVMs'.

  The run's own JVMs, and no other (JF-695). HotSpot binds a JVM's attach socket, and `jcmd` looks for it, in
  `confstr(_CS_DARWIN_USER_TEMP_DIR)`, the temp folder every program of the user's shares, whatever `TMPDIR` says,
  and libSystem appends `DIRHELPER_USER_DIR_SUFFIX` to that folder, and to the user's cache and user folders
  (`_CS_DARWIN_USER_CACHE_DIR`, `_CS_DARWIN_USER_DIR`) too; a JVM's `java.io.tmpdir` follows the temp folder. So the
  wrap gives each run with the network a new name, `jclaw-<16 random hex digits>` (`HarnessSandbox.newAttachFolder`):
  an empty folder at it in the temp folder, with mode 700, and in the cache and user folders a symlink at it to `.`,
  the folder it stands in. It starts the command through `/usr/bin/env DIRHELPER_USER_DIR_SUFFIX=<that name>`, after
  the caller's environment so a model's `env` cannot move it, and the allow names only `.java_pid<n>` directly in that
  temp folder (`regex #"^<folder>/\.java_pid[0-9]+$"`). The three folders are the ones `getconf DARWIN_USER_TEMP_DIR`,
  `DARWIN_USER_CACHE_DIR` and `DARWIN_USER_DIR` name (`HarnessSandbox.macUserFolders`), not `java.io.tmpdir`, so a
  JClaw started with another `-Djava.io.tmpdir` still makes the folder where the run's JVMs bind
  (`HarnessSandboxTest.macARunsFolderIsWhereMacOsNamesTheTempFolderWhateverJavaIoTmpdirSays`). A JVM
  of JDK 8, 11, 17, 21 or 27 started with the variable bound there and its own `jcmd` attached there, while an
  unsuffixed `jcmd -l` did not list it (measured outside a sandbox); JDK 25's inside the run does both, and its socket
  is in that folder while it runs and gone once it stops (`SandboxJvmAttachTest.aCodingRunStillAttachesToAJvmItStartsItself`
  and its twin for main). A JVM outside the run binds in the shared folder, so the run attaches to none: not through
  its own folder, where `jcmd` finds no socket and its SIGQUIT is refused, and not by connecting to the socket in the
  shared folder, with `env -u DIRHELPER_USER_DIR_SUFFIX` or a client of its own (`Operation not permitted`). That was
  measured from a coding run and from main under the key with the network allowed and denied, against a throwaway
  JVM whose listener an unconfined `jcmd` had started, which then still answered outside
  (`SandboxJvmAttachTest.onMacARunUnderEitherKeyCannotAttachToAJvmOutsideItWhoseListenerIsUp`); on the profile
  before, the coding run's `jcmd` answered (`VM.version`), and `GC.heap_dump` had the JVM write where the run could
  not. The same holds for JClaw's new JVM after a restart, whose pid the run's profile does not name: a run started
  before a stand-in JVM existed, whose listener an unconfined `jcmd` then started, was refused both ways
  (`onMacARunStartedBeforeAJvmCannotAttachToItOnceItListens`), where on the profile before it attached. Nor does a run
  attach to a JVM another run started: from a second coding run and from main under the key, with the network allowed
  and denied, `jcmd` was refused both through the run's own folder and with the first run's name as the suffix, while
  the first run's own `jcmd` answered before and after (`onMacARunCannotAttachToAJvmAnotherRunStarted`). The operator
  kept a run's attach to the JVMs it starts over no attach at all (JF-682 comment 17428, answering 17410); this keeps
  it without the JVMs outside.

  The run writes to the shared temp folders, so more rules keep a socket out of that folder and a declared socket's
  name from being given to another. No socket may be renamed or hard linked but the attach sockets in the run's own
  folder (`.java_pid<pid>` and the `.tmp` name HotSpot binds first), and Seatbelt judges a hard link by its source;
  no run's folder or link (`jclaw-<hex>` in the temp, cache or user folder) nor any folder above them may be renamed
  or removed, which also refuses a rename over one, as a replaced folder is removed; and neither a declared socket nor
  a folder above it may be renamed or removed. So a listening JVM's socket takes no link or rename into the run's folder, the folder can be
  neither moved, removed nor replaced by another folder, and a symlink there to the socket outside opens nothing
  behind it, since Seatbelt checks the path it resolves to: from a coding run and from main under the key, `ln`,
  `mv`, `mv` and `rmdir` of the folder, and a `rename` over it all fail with `Operation not permitted`, and `curl`
  through the symlink and to the socket itself fails to connect, where unconfined both connect and `jcmd` with a
  folder holding a hard link of the socket attaches; and the run's `rm` and `mv` of its cache and user links fail
  with `Operation not permitted`, the links staying
  (`SandboxJvmAttachTest.onMacARunUnderEitherKeyCannotPutAnOutsideJvmsSocketInItsAttachFolder`). The wrap makes all
  three before the run starts: a folder the run made itself at a free name could be another moved there, while one
  already at the name cannot be replaced (by the rule). Made beforehand, they are also ordinary: a folder libSystem
  makes itself, for a suffix whose folder is missing, carries the `sunlnk` flag and the `com.apple.rootless`
  attribute, and the operator's own `rmdir` of it fails with `Operation not permitted` (measured), while the folder
  and links the wrap makes carry neither. A wrap whose folders cannot all be made refuses the run and removes what it
  made (`HarnessSandboxTest.aRunWhoseFoldersCannotBeMadeIsRefusedAndLeavesNoneBehind`). Without the declared-socket
  rule, a declared socket's folder
  moved away and another holding a socket of the same name moved into its place was answered (measured); without
  the first, a foreign socket could be renamed or hard linked to a `.java_pid` name (measured under
  `shell.sandbox.network=deny` before the rule covered it). With them, `mv`, `ln` and `renamex_np` with
  `RENAME_SWAP` fail with `Operation not permitted`, and a folder may still move but its socket keeps its own name
  (`SandboxLocalServiceTest.onMacACodingRunCannotGiveAnotherSocketADeclaredOrAJvmAttachSocketsName`). JClaw's own
  listening socket takes no other `.java_pid` name either: the run's `ln` and `mv` of it to `.java_pid1` are refused,
  while the same link made outside the sandbox answers `jcmd 1`
  (`SandboxJvmAttachTest.aCodingRunCannotSignalOrAttachToJclawsOwnJvm` and its twin for main).

  LaunchServices: `(deny lsopen)`, as for a custom agent, the operator's ruling (JF-695 comment 17433). `open -g -j
  -n` of a throwaway app fails with exit 1 and starts nothing, from a coding run and from main under the key with the
  network allowed and denied, where an unconfined run's `open` of the same app started it and it wrote in the home
  folder, where none of those runs can write (`SandboxLocalServiceTest.onMacARunUnderEitherKeyCannotHaveLaunchServicesStartAnApp`).
  On the profile before, the coding run's `open` returned 0, and an app it started attached to JClaw for it (measured
  by a throwaway probe for JF-682 comment 17436).

  screen (JF-712): a client's `screen -S <name> -X screen …` to a session started outside gets `Cannot access
  $TMPDIR/.screen: Operation not permitted`, and the session writes nothing, from a coding run and from main under the
  key with the network allowed and denied, where an unconfined run's same call had the session write in the home
  folder, where none of those runs can write
  (`SandboxLocalServiceTest.onMacARunUnderEitherKeyCannotHaveAScreenSessionStartedOutsideRunACommand`). On the
  profile before, each client exited 0 and the session wrote the file.

  The costs: such a run cannot remove a socket file it made, wherever it lies (`rm` fails with `Operation not
  permitted`), and connects to no socket of its own but a JVM's, so a tool that talks to itself through a socket file
  fails, Python's `multiprocessing.Manager` among them (an inference from the rule, not measured: no real harness has
  run under this profile yet, JF-700). A custom agent's run gets a temp folder of its own for that, but a key-confined
  run keeps the shared one, where a folder it made can be moved into its write root, so its write root reopens no
  socket either (`onMacMainConfinedUnderTheKeyReachesNoSocketInItsOwnWorkspace`). A harness cannot open a browser,
  for a sign-in or a link. The operator's `jps` and `jcmd -l` list no JVM a run with the network started, since its
  performance data is in the run's folder too, and both list it, and `jcmd` attaches to it, with
  `DIRHELPER_USER_DIR_SUFFIX` set to that folder's name (measured with JDK 25 outside a sandbox). The cache and user
  links keep the operator's caches for the run, so a compiler's cache stays warm: a hello-world `swiftc` took 22 s
  and wrote 16 MB into an empty cache folder of its own, and 0.2 s through the link (measured).

  The folders outlive the run. A process the run leaves behind, such as a Gradle daemon or a background command, can
  ask libSystem for them after the run's own process exits, and libSystem would make a missing one again as a folder
  the operator cannot remove, so the wrap does not remove them when the run ends. Instead each wrap starts, at most
  once an hour and on a thread of its own, `HarnessSandbox.sweepAttachFolders`, which removes the folders of each run
  whose temp folder, its `hsperfdata_<user>` folder or, once that is gone, its links last changed more than
  `ATTACH_FOLDER_LIFETIME` ago: three days, the age at which macOS's dirhelper job cleans the temp folder (its launchd
  job sets `CLEAN_FILES_OLDER_THAN_DAYS=3` and runs daily; read, not watched). It removes a temp folder only when it
  holds nothing or an empty `hsperfdata_<user>` folder, deletes the links only with it or once it is gone, follows no
  link, and leaves a folder still holding a file, such as a live JVM's perf data, for dirhelper
  (`HarnessSandboxTest.aRunsFoldersAreRemovedOnlyOnceItsTempFolderHoldsNothingOfItsOwn`,
  `theSweepRemovesOnlyRunsUnchangedSinceTheCutoff`). Left open: a process of a run that goes three days without
  changing its temp folder and then asks for one of the folders gets one libSystem makes, which the operator cannot
  remove (an inference from the measured flags, not seen). A test class that wraps removes its runs' folders in its
  teardown through `ShellSandboxDefaults.reset`, which records them with `HarnessSandbox.recordAttachFoldersForTest`.

  Under `shell.sandbox.network=deny` `(deny network*)` already refuses every socket, a JVM's attach socket included,
  so the run gets no folders and no suffix, and no socket may be renamed or hard linked at all
  (`(deny file-write-unlink file-link (vnode-type SOCKET))`): such a run writes to the temp folder the runs with the
  network connect in, and sees their folders there, which the rule keeping them in place still covers
  (`SandboxLocalServiceTest.onMacMainUnderNetworkDenyCannotGiveASocketAJvmAttachSocketsName`). A JVM such a run
  starts binds no attach socket and leaves none behind, and its `jcmd` fails after 10.5 s (measured under those two
  rules alone).
- **Linux** — `linuxArgv(argv, writeRoot, allowances, configKey, ownRuntime, pids)` gives the run what a custom
  agent's has: `--unshare-user`, a PID namespace and a session of its own (`confinedRunPids`), and runtime folders of
  its own over `/run` and `/var/run`. JClaw's pid then names nothing in the run, the kernel refuses `/proc/<pid>/root`
  and `/proc/<pid>/cwd` across the user namespace, which led to the host's `/tmp` and JClaw's attach socket, and the
  sockets services keep under `/run` are gone; a declared socket is bound back read-only after them, where it
  still takes a connection, and so is the file `/etc/resolv.conf` points at, so a name still resolves
  (`SandboxLocalServiceTest.onLinuxANameStillResolvesInACodingRunAndInMainUnderTheKey`: in the dev image with
  `/etc/resolv.conf` linked to systemd-resolved's stub under `/run` it passes, and with that bind removed it fails).
  A JVM the run starts keeps its attach socket in the run's own `/tmp`. What stays open, as bwrap decides what is
  mounted and not what is connected to: a socket in the write root or under a folder the harness
  declares, and the table's Linux rows, a socket file elsewhere on the root and an abstract socket while the network
  is allowed
  (`HarnessSandboxTest.linuxAKeyConfinedRunIsInNamespacesOfItsOwnWithItsOwnRuntimeFolders`). The Linux run
  tests in `SandboxJvmAttachTest`, `SandboxSignalTest` and `SandboxLocalServiceTest` ran in the dev image as uid 1000
  under `seccomp-bwrap.json`, with `/run/user/1000` given as a tmpfs (they skip where the user has no writable folder
  under `/run`, as a service account often has none). On the unfixed code, six failed: every signal reached a
  process outside, `kill -0` reached JClaw from a coding run and from main under the key, and a socket under `/run`
  answered both. `jcmd` to JClaw failed there already: a bwrap that is not setuid makes a user namespace anyway, and
  the run's own `/tmp` hides the socket. On the branch all pass but one case. Docker mounts no new procfs
  (`OWN_UNDER_OUTER_PROC`), so the run keeps the container's `/proc`, where the pid its shell gives a JVM it started
  names no process: `jcmd` fails with `non existent JVM pid`, as `ps` does, so there a run attaches to no JVM it
  starts (`SandboxJvmAttachTest.onLinuxWithTheHostsProcACodingRunCannotAttachToAJvmItStarts`), which the operator
  accepted, as for a custom agent's run (JF-682 comment 17428, answering 17414). Started with `--security-opt
  systempaths=unconfined`, the container mounts the run's own procfs (`OWN`), and all three classes pass, a JVM the
  run starts attaching from a coding run and from main under the key. With bwrap made setuid in the dev image (the
  container given `SYS_ADMIN`, `NET_ADMIN` and `SYS_PTRACE`, which setuid bwrap keeps and a host's root has), the
  unfixed code let `jcmd` attach to JClaw:
  `VM.version` answered from a coding run and from main under the key. On the branch the attach is refused there,
  and the three classes pass as in Docker's default shape, but for
  `SandboxSignalTest.aLaterRunCannotSignalWhatAnEarlierRunLeftAndExecStopsItForTheAgent`, a custom agent's test,
  which fails under setuid bwrap on the unfixed code too: it never finds the run's `sleep` among the processes the
  JVM lists.

**Readiness is a launch, not a lookup.** `HarnessSandbox.availability()` is the one check behind
`GET /api/sandbox`, every key-confined `wrap` and `wrapCustomAgentShell`. On Linux it runs
`bwrap --ro-bind / / --dev /dev --proc /proc --tmpfs /tmp true` (`ExecutableProbeSupport.probeCapturing`'s
argv overload; `--unshare-user --cap-drop ALL` goes after `bwrap` when the process runs as root, which is how the container
runs — a root bwrap makes no user namespace of its own and needs CAP_SYS_ADMIN, which Docker drops; `linuxArgv` adds it too)
and reports bwrap's first output line, trimmed to 200 characters, plus a pointer to
the compose seccomp and AppArmor settings under `JCLAW_CONTAINER=1`, or to INSTALL.md's Ubuntu
profile when bwrap stops at `setting up uid map` (JF-413); a success is cached until
`DependencyHealth` launches it again, a failure is probed again on the next call. On macOS it is still the `sandbox-exec` lookup. Where it
fails, a custom agent's `exec` returns `ToolErrorTemplates.shellSandboxUnavailable` (`shell_sandbox_unavailable`)
and starts nothing; `main`'s under `shell.sandbox` keeps the `SandboxUnavailableException` abort.
On Linux a custom agent's run, and since JF-682 any run under either key, needs one launch more,
`confinedRunPids` (above), which picks its PID namespace and refuses the run the same way where none starts;
`GET /api/sandbox` does not report it, and the user guide says so instead: folding it into `availability()` would
also refuse `main`'s fenced `exec`, which needs no PID namespace of its own.

**Docker.** The image installs `bubblewrap`, and `docker-compose.yml` starts the container with
`security_opt: ["seccomp=./seccomp-bwrap.json"]`: Docker's default profile (moby/profiles
`seccomp/default.json`, pinned by the SHA the compose comment names) plus one appended rule allowing
`clone`, `unshare`, `mount`, `umount2` and `pivot_root`. `clone3` keeps its ENOSYS so glibc falls back to
`clone`; `setns` is absent because bwrap calls it only for `--userns`/`--pidns`, which JClaw never
passes. On a host with AppArmor, Docker's `docker-default` profile denies bwrap's mounts even so
(`Failed to make / slave: Permission denied`, unlogged, since an explicit deny is not audited), so compose
also sets `apparmor=unconfined`, which lifts that profile alone; on an Ubuntu 23.10+ host the container then
needs the host's bwrap AppArmor profile too, or the user-namespace restriction stops bwrap at its uid map.
Measured on Ubuntu 24.04 with the container check (JF-413): both agent kinds confined exactly as on Docker
Desktop. There a bwrap Docker starts itself, as the entrypoint or by `docker exec`, stays refused at its uid
map under the host profile while one a process in the container starts passes, so every container check
(INSTALL.md's, `install-docker.sh`'s) starts bwrap from `sh`, as JClaw's JVM does. A profile of JClaw's own in place of `unconfined` is JF-414. Never `seccomp=unconfined`,
`privileged` or `cap_add: SYS_ADMIN`; `DockerSandboxConfigTest` pins the three files. The file ships in the dist beside the compose file, which `jclaw.sh` reads.

**Both fail closed.** With a key on and no working mechanism (native Windows; a host missing
`sandbox-exec`/`bwrap`; a `bwrap` that cannot create its namespaces, such as a WSL2 kernel with
unprivileged user namespaces disabled or Docker's default seccomp profile), `HarnessSandbox.wrap`
throws `SandboxUnavailableException` and the caller aborts the run rather than launching
unconfined. Never add a fallback that launches anyway.

**What the shell sandbox does and does not change.** It bounds *reach*, not grammar. `exec`'s
first-token allowlist is still a UX guardrail rather than a metacharacter defence — `echo hi;
rm -rf ~/Documents` still passes it and still runs both statements — but with `shell.sandbox`
on, the `rm` fails on every path outside the workspace. Do not "harden" the allowlist into
per-token gating; `ShellExecToolTest.commandCompositionRunsBothCommands` pins that posture
deliberately.

**Known limits nobody is to file again (JF-709).** On 2026-12-29 the operator judged the open sandbox tickets by the bar for
security work ([AGENTS.md](../../AGENTS.md), Policy) and closed those below it. Each closed ticket holds its reason. File
one again only with something that changes the judgment: a way in for somebody else, on a standard install.
- **What only gets past the Main Agent's fence.** Its commands can already leave something that runs outside it, so a new
  way past gains nothing (JF-794, JF-796, JF-1473, JF-1667).
- **What needs a link the operator made**, at an agent's workspace or skills folder, or at a harness's settings (JF-467,
  JF-1529, JF-1532, JF-1631, JF-1648, JF-1659).
- **What needs a STDIO MCP server with fewer limits** whose program lies where an agent's command may write (JF-1481,
  JF-1489, JF-1537, JF-1618).
- **What needs an unusual folder or moment**: an install on a volume of its own, a coding run in the home folder or in a
  skills folder, a moved skills library, or a forced reinstall or a delete under way (JF-1571, JF-1617, JF-1629, JF-1630,
  JF-1638, JF-1665).
- **A custom agent changing its own copies of the built-in skills** (JF-1660), since it can add skills of its own anyway.

**The `browser` tool sits outside the boundary**, and this is a measured verdict rather than an
omission. Two independent reasons, either sufficient:

1. Playwright's Java client spawns its own driver, which spawns Chromium — JClaw never builds a
   Chromium argv, so there is nothing for `wrap` to prefix.
2. Under a macOS Seatbelt profile, Chromium's own child-process sandbox cannot initialize
   (`sandbox initialization failed: Operation not permitted`) and the browser aborts with
   `GPU process isn't usable. Goodbye.` It launches only with `--no-sandbox`, which trades the
   per-renderer confinement that actually defends against a hostile page for a coarse
   filesystem jail. (Under Linux `bwrap` it does launch — the block is macOS-specific, but
   reason 1 is not.)

Confining the browser means confining the whole JVM (a container, firejail), which is the
operator-side mitigation `ShellExecTool`'s security-posture Javadoc already names.

**Testing note.** `shell.sandbox` is process-global Config-DB state read on every
`ShellExecTool.execute`, and it outlives a test class, so the next class in the JVM would run
`exec` under whatever a test left set. `shell.allowlist` and `agent.main.shell.allowGlobalPaths` outlive
it the same way. Any test that changes one of them, or runs `exec`, calls
`ShellSandboxDefaults.reset()` in `@BeforeEach` and `@AfterEach`. A class whose subject is how `exec`
behaves rather than confinement calls `resetUnconfined()` instead before each test, which sets
`HarnessSandbox.setCustomAgentOverrideForTest(CustomAgentOverride.PASSTHROUGH)`
so a custom agent's run is not refused on a host without a working sandbox;
`CustomAgentOverride.unavailable(reason)` stands in for a failed readiness probe, and `reset()`
puts it back to `CustomAgentOverride.NONE`. The override is read only by
`wrapCustomAgentShell`, `wrapMainFence`, `wrapCodingRunFence`, `wrapMcpServer`, `wrapJclawEdit` and `wrapScript`
(after its folder check), never by a run either key confines. A test that starts a script resets them the same way. A real confined run needs
`@EnabledOnOs(OS.MAC)`, or Linux with `assumeTrue(HarnessSandbox.availability().available())`, and
must target a genuinely-denied path under `$HOME` — **not** the temp tree, which the profile grants
for `TMPDIR`. Tests that need `main` use an unsaved `Agent` named `main`, never a seeded row.
A test that needs a JVM to attach to starts a throwaway one and stops it (`SandboxJvmAttachTest`),
never a JVM that is already running. A test that sends a signal aims it at a throwaway `sleep` it
started (`SandboxSignalTest`), never at a pid it did not start and never at `-1`. A test that signals a
whole process group (`kill 0`) builds the run's argv with `wrapCustomAgentShell` and starts it from a
launcher that has made a session of its own and checked that it leads its group
(`SandboxSignalTest.inAProcessGroupOfItsOwn`), never through `exec`, whose run is in the test JVM's group. A test that needs a local service starts its own Unix socket server at
the path in question (`SandboxLocalServiceTest`): it never connects to a real runtime's socket and never
starts a container. A test of a service that would run a command for the fenced shell starts its own tmux or screen
server under a name of its own and stops it, and asks the host's systemd manager only to `cat` a file of its own in a
unit it collects (`SandboxSameUserServiceTest`). A test of a socket in tmux's real folder on macOS makes that folder,
removes it and moves it only where it was missing
(`SandboxLocalServiceTest.onMacTheMainAgentsFencedCommandReachesNoSocketInTmuxsFolder`): a regression would carry the
operator's tmux sessions away. A test that sends SIGQUIT inside a run aims it at the run's shell from a subshell,
`(kill -QUIT $$)`: `sh` starts a background job with SIGQUIT ignored, so `cmd & kill -QUIT $!` ends the job only
when the signal arrives before the job has set that up (measured under CPU load: 13 of 300 runs ignored it).
