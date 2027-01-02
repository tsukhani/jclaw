# Coding Runs

A coding run gives a job to a separate coding agent, such as Claude Code, Codex or Pi. Use one for work on code that needs an agent made for it, such as a large refactor. The coding agent is its own program, with its own tools and its own login.

## Set it up {#set-up}

1. Install the coding agent on the computer that runs JClaw, and sign in to it there. In Docker, put it in a system folder of the image, such as `/usr/local/bin`, not in the home folder.
2. Open [Settings](/settings) › **Coding**. Under **detected**, click the coding agent. This fills in **acp.command**.
3. To let an agent other than the Main Agent start runs, switch on **ACP External Harness** on its [Agents](/agents) page.
4. Ask in chat: "Use the coding agent to write a script that renames my photos by date."

If yours is not listed, type its command under **detected** and press **Add**. While **acp.command** is empty, JClaw refuses every coding run.

:::gotcha Claude Code never asks before it acts
JClaw starts Claude Code in its `bypassPermissions` mode, whatever your own settings say. [The sandbox](/guide#coding-runs-sandbox) is then the only limit on the run.
:::

## Change how runs work {#settings}

These are in Settings › **Coding**. They apply at once.

| Setting | Default | What it does |
|---|---|---|
| **acp.model** | The coding agent's own model and login | Uses a model you choose instead. |
| **acp.appEffort** | **medium** | How hard it thinks when it [builds an app](/guide#apps). Other runs keep its own level. |
| **acp.workdir** | The agent's workspace | The folder in which each run gets its own folder. |
| **acp.sandbox** | **Off** | How strictly runs are fenced in. See [the sandbox](/guide#coding-runs-sandbox). |
| **acp.mode** | **batch** | How JClaw follows the run. |

**acp.model** depends on the coding agent. Claude Code and Codex can use a model from your providers. For Claude Code, the provider must speak Anthropic's API, as Ollama and OpenRouter do. Pi, Gemini CLI and opencode can change the model, but not the provider, so they refuse a model that you pick in Settings. Ask the Main Agent to set the model by its name instead. The others refuse to run while a model is set.

The Main Agent can also use a model that you name for one run. Other agents cannot.

### Choose a mode {#mode}

If the panel says **real ACP over stdio replaces the command above**, ignore **acp.mode**. JClaw then sees every step.

If it does not, choose **json**. **rpc** does the same, and also passes on requests for approval from coding agents that can send them.

With **batch**, JClaw sees nothing until the run ends, so its log stays empty until then.

An amber **ACP · adapter** badge under **detected** means that an adapter is missing. Point at the badge to see how to install it.

## Watch a run {#watch}

| Where | What you see |
|---|---|
| The chat's **Running work** section | The run's latest steps. **Open full run** shows them all, and **Stop** ends it. |
| The [Tasks](/tasks) page | For a run that a task started. Open the task's run and look under **Coding runs**. |
| The [Dashboard](/) | Every run. In **Recent Activity**, choose **Coding runs** and click a name. |

The log has one line for each step. **Tool** is something the coding agent used, **Message** is what it wrote, and **Thinking** is its reasoning. **Step** is something that JClaw did, such as opening the folder.

While a run is going, **Kill** stops it at once. If a run did not complete, the reason is at the bottom of the log.

When JClaw stops a run, it also asks Docker to end the containers that the run started with `docker run`. A container started in the background with `-d` stays. So does one whose program ignores the request. To avoid that, add `--init` to the command, for example where the coding agent starts an MCP server.

## Find the files {#output}

Each run works in a folder of its own, in `workspace/<agent>/coding/`. The folder is named after the task.

To go on with earlier work, name its folder:

> "Continue in create-fibonacci-program and add tests."

A name that does not exist makes a new folder. It must be one name, not a path.

To keep runs somewhere else, set **acp.workdir** to a full path or one that starts with `~/`. Your agent can open the files later only if they are inside its workspace.

When a run ends, JClaw deletes the packages it downloaded. Everything else stays, even when you delete the run, so remove old folders yourself.

:::tip If you run JClaw from a Git clone
Set **acp.workdir** to a folder outside the clone, such as `~/coding-runs`. Otherwise the coding agent may take JClaw's own repository for your project.
:::

## Limits and failures {#limits}

JClaw stops a run that takes 30 minutes in total. Except in **batch** mode, it also stops a run that does nothing for five minutes, or that prints more than 400,000 bytes. In batch mode, it keeps the first 400,000 bytes of the reply and says at the end that the rest is missing. The [subagent limits](/guide#subagents-limits) set both times.

A run from your web chat or voice mode starts without asking you. From anywhere else, it follows [Tool Approvals](/guide#settings-security-tool-approvals).

| Message | What to do |
|---|---|
| "is not permitted for agent" | Switch on **ACP External Harness** for that agent. |
| "needs an external harness" | Set **acp.command**. |
| "exceeded its 300-second idle budget" | Raise **defaultRunTimeoutSeconds**. |
| "exceeded the absolute 1800-second ceiling" | Split the job, or raise `subagent.maxWallClockSeconds`. |
| "ACP harness exited" and a number | Read the rest. It is the coding agent's own error. |
| "no folder could be created" | Check **acp.workdir** for a typing error, a drive that is not connected, or missing access. |
| "requires operator approval" | You did not approve the run, or JClaw could not ask you. |
| "does not offer the bypassPermissions permission mode" | Remove `permissions.disableBypassPermissionsMode` from your Claude Code settings. |

## The sandbox for coding runs {#sandbox}

Coding runs have a sandbox setting of their own, apart from [the one for shell commands](/guide#settings-security-sandbox). **acp.sandbox** decides which runs get the full sandbox:

| Choice | Full sandbox for |
|---|---|
| **Off** (default) | No run. Every run gets the basic fence. |
| **Untrusted channels only** | Runs that do not come from your web chat or voice mode. The others get the basic fence. |
| **Every run** | All runs. |

A run that a task starts counts as coming from the chat where the task was made.

If JClaw cannot start its sandbox, it refuses the run. It never starts one without a fence.

### What the basic fence allows {#basic-fence}

A run behind the basic fence can read and change every file that your account can, with a few exceptions. That includes your SSH keys, other agents' workspaces, and JClaw's own code and Git history.

The exceptions, which it can neither read nor change:

- JClaw's `data`, `certs` and `logs` folders
- JClaw's backups
- the folders where JClaw keeps skill and MCP server credentials

It also cannot change the program files of an MCP server that you gave extra access. In Docker, it cannot change system folders such as `/usr`, or JClaw's own code. It cannot use `sudo`. On a Mac, it cannot open apps or control them with AppleScript. On Linux, your [kernel](/guide#settings-security-linux-kernel-limits) decides whether it can stop other programs.

### What the full sandbox allows {#full-sandbox}

| | On a Mac | On Linux |
|---|---|---|
| **Can change** | Its own run folder, temporary folders, and the coding agent's own settings | Its own run folder, and a temporary folder of its own |
| **Can read** | Most files that your account can | Files outside your home folder, and the coding agent's own settings |

It cannot read these on either system:

- `~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.config/gcloud`, `~/.kube` and `~/.netrc`
- JClaw's `data`, `certs`, `conf`, `logs`, `.git` and `.claude` folders
- JClaw's backups, and the skill and MCP server credentials it keeps

It also cannot stop or attach to programs outside the run, or open apps on a Mac. Docker and your SSH agent are closed to it through their usual sockets. To have a run change JClaw, see [Let a run edit JClaw itself](/guide#coding-runs-edit-jclaw).

JClaw opens the settings of Claude Code and Pi only, such as `~/.claude`, and not in **batch** mode. Another coding agent may fail to start or to sign in, above all on Linux.

### What the full sandbox does not stop {#sandbox-gaps}

- **The network.** It is always open, because the coding agent needs it. A run can send any file it can read to any address.
- **Reading your other files.** On a Mac, a run can read the rest of your home folder.
- **Changes to the coding agent's settings.** On a Mac, a Claude Code run can add a hook to `~/.claude/settings.json`. Your own Claude Code sessions then run it.
- **Harm in the run's own folder.** A run can delete the files there.
- **New secrets in a run's folder on Linux.** If a run works in your home folder, it can read a secret that another program saves there meanwhile. Give runs a folder of their own.

### When the sandbox refuses a run {#sandbox-refusals}

| Cause | What to do |
|---|---|
| **This host has no sandbox mechanism** | On Linux, install `bwrap`. On Windows, run JClaw in WSL2. |
| With the full sandbox, the run's folder is, holds or is inside a protected folder or JClaw's own folder. The agents' workspaces are allowed. | Set **acp.workdir** to a folder of its own, such as `~/coding-runs`. |
| With the full sandbox, a link leads to a protected folder or to another agent's workspace | Replace the link with a real folder. |

On Linux, Codex may say "No permissions to create a new namespace". Set **acp.command** to `codex exec -s danger-full-access`. JClaw's own fence still applies.

## Let a run edit JClaw itself {#edit-jclaw}

You can ask for a run that works in JClaw's own folder, for example to fix a bug. JClaw asks you every time, whatever Tool Approvals says. Your answer covers one run.

JClaw asks only when all of these are true:

- You wrote the request in your own web chat, and the page is open.
- The conversation has not read outside content, such as a web page or a file. If it has, start a new one.
- JClaw runs on a Mac, from a Git clone, in production mode (`./jclaw.sh start`).
- JClaw can start its sandbox.

### What that run can change {#edit-jclaw-reach}

| **acp.sandbox** | What the run can do |
|---|---|
| **Off** or **Untrusted channels only** | Work as a developer does: change JClaw's folder and any other file your account can, run tests, and commit. |
| **Every run** | Change most of JClaw's code, but not commit it. You review the changes. It cannot run JClaw's Java or web tests. |

In both cases, `data`, `certs`, `logs`, backups and stored credentials stay hidden. With **Every run**, your SSH and cloud keys and the agents' workspaces stay hidden too.

If you change the setting between your approval and the start, the stricter choice counts.

:::gotcha Review the changes before you restart JClaw
Even with **Every run**, a run can change files that JClaw uses before you look, such as `sidecar/`, `conf/` and `jclaw.sh`. It can also change `~/.claude`, which Git does not show. Approve only a task you trust.
:::

### Answer the request {#edit-jclaw-answer}

The request, **Approve a coding run that edits JClaw**, appears above the message box. Read **Task**, **Can write** and **Stays hidden**, then press **Approve** or **Decline**. After five minutes without an answer, the run does not start.

The chat keeps a record of each request:

| Record | Meaning |
|---|---|
| **Waiting for you** | It needs your answer. |
| **Approved** | The run started. The record links to it. |
| **Did not start** | You approved it, but it could not start. The record says why. |
| **Declined** | You refused it. |
| **Lapsed** | You did not answer in time, the turn stopped, or JClaw restarted. |
| **Not asked** | One of the conditions above was not met. The record says which. |
