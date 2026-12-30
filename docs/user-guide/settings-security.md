# Settings: Memory & Security

These two groups of the [Settings](/settings) page decide what agents remember, and what they may do on your machine.

## Memory: Limits {#memory-limits}

These settings decide how many memories an agent sees in each turn. More memories give an agent more to go on, and make each turn cost more.

| Setting | Default | What it does |
|---|---|---|
| **Core memories per turn** | 20 | The most important facts. They load on every turn. |
| **Recalled memories per turn** | 10 | Memories that match your message. |
| **Linked memories recalled together** | 10 | Memories linked to a recalled one, such as later steps of a routine. They come on top of the recalled ones. |
| **Consolidation overlap** | 0.3 | How many words a new memory must share with an old one before JClaw checks whether it replaces the old one. Use a value above 0, up to 1. |

The three counts must be 1 or more. See [Memories](/guide#memory) for how agents save and recall them.

## Memory: Embeddings {#memory-embeddings}

With **Vector memory** on, an agent finds a memory by its meaning, not only by its words. It is off by default, and memory then matches keywords.

1. Mark a provider you host as local in [LLM Providers](/guide#settings-providers-llm-providers).
2. Switch on **Vector memory**.
3. Pick the provider and an embedding model.
4. Press **Check model**, then **Save**.

Only local providers are offered, because JClaw sends the full text of each memory to the model. You decide which providers count as local, so mark only servers you control.

If you change the model later, the panel shows **needs re-embedding**. Press **Re-embed now**. Until it finishes, recall is less accurate.

## Memory: Reranker {#memory-reranker}

**Rerank recalled memories** asks a second model to put the recalled memories in a better order. It is off by default and uses local providers only. A small instruct model is enough.

## Tool Approvals

Some actions can do harm: running a shell command, starting a coding run, installing an app, or printing to an unknown address. This setting decides what happens when such an action comes from **your own** message.

| Choice | What happens on your own turns |
|---|---|
| **Allow** (default) | The action runs. |
| **Ask** | JClaw asks you in the agent's Telegram chat with you. With no Telegram chat connected, it refuses. |
| **Deny** | JClaw refuses. |

Your own turns are messages from the web chat, voice mode, or a Telegram, Slack or WhatsApp account that JClaw knows is yours. A Slack connection with no owner saved cannot tell, so JClaw treats your messages there as someone else's.

Some actions in your own Chrome are stricter: **Allow** refuses them. See [Chrome](/guide#settings-agents-chrome).

### When someone else sends the message

Messages from other people are always held to a stricter rule:

- **On Telegram**, JClaw asks you in your private chat with the bot, whatever you chose above.
- **On Slack and WhatsApp**, JClaw refuses. With **Ask**, it asks in the agent's Telegram chat with you instead.
- **When they message the Main Agent**, the action is refused and you are not asked.

Other people's messages never get the shell or the `jclaw_api` tool. Your own messages in a group or a Slack channel do not get them either, because other people can read the reply. See [What jclaw_api lets each agent do](/guide#agents-jclaw-api-permissions).

### Answering an approval prompt

The prompt shows everything the action would do. A long one comes in several messages, and the buttons are on the last. JClaw refuses an action that is too long to show you.

If you do not answer in 300 seconds, the prompt expires and the action does not run. Change the time with `telegram.approval.timeout-seconds`, which covers Slack too.

### Standing approvals

**✓ Always** on a prompt lets that agent use that tool without asking again, on your own turns only. It lasts until you revoke it, and it overrides **Ask** and **Deny**.

:::gotcha An agent stopped asking
A standing approval is the usual reason. The panel lists every one. To revoke it, open the agent's page and find **Standing Tool Approvals**.
:::

## Shell Execution

These settings apply to every agent that has the shell. Give an agent the shell, or take it away, on its [Agents](/agents) page.

| Setting | Default | What it does |
|---|---|---|
| **allowlist** | A list of common commands | The commands agents may run. JClaw checks only the command's name, not what follows it. |
| **defaultTimeoutSeconds** | 120 | How long a command may run when the agent sets no time. An agent can ask for up to 600 seconds. |
| **sandbox** | Off | Which of the Main Agent's commands get the full sandbox. **Untrusted channels only** means every message that does not come from the web chat or voice mode. |
| **sandbox.network** | Allow | Whether commands in the full sandbox can use the network. |
| **macAutomation** | Off | Whether the Main Agent's commands can open and control apps. Shown only on a Mac. See [Control Mac apps](/guide#settings-security-mac-automation). |
| **backgroundLifetimeHours** | 24 | How long a program may keep running after its command ends. 0 means no limit. |

:::gotcha The allowlist is broad
The first list includes `python3`, `node` and `curl`, which can do almost anything. Remove what your agents do not need.
:::

### Running in the background

This list shows programs that kept running after a command ended, such as a web server. Each row shows the command, the agent, the start time and the addresses it listens on. **Stop** ends the program.

JClaw also stops a program when its time runs out, or when you delete its conversation or its agent.

*(every network interface)* means that other machines on your network can reach the program. Stop any program you did not expect.

A program that cut itself off from its command is not listed. Stop it from a terminal.

## The sandbox {#sandbox}

The sandbox limits which files and programs a command can reach. How strict it is depends on the agent:

| Commands of | What they can reach |
|---|---|
| **A custom agent** | Always the full sandbox. They write only in the agent's workspace, temporary folders and [folders you add](/guide#tools-folders). They cannot read the rest of your home folder. |
| **The Main Agent, sandbox off** | Your files, as you can. They cannot open JClaw's data or certificates, or change its code or, in Docker, system folders. They can read its logs and database backups, but not change them. |
| **The Main Agent, sandbox on** | They write only in its workspace and temporary folders. On a Mac they can still read your home folder, except secrets such as `~/.ssh` and `~/.aws`. On Linux your home folder looks empty. |

A subagent gets the same limits as the agent it was copied from.

Commands in the full sandbox also cannot:

- stop or attach to programs that another command or you started
- reach Docker or your SSH agent through their usual sockets
- open apps with `open` on a Mac

The Main Agent's commands cannot use `sudo`, even with the sandbox off. On a Mac, they cannot open or control apps either, unless you turn on **macAutomation**.

### Control Mac apps {#mac-automation}

Turn on **macAutomation** to let the Main Agent open apps, run AppleScript, shortcuts and Automator workflows, and take screenshots. The commands `open`, `osascript`, `shortcuts`, `automator` and `screencapture` then work without being on the allowlist.

:::gotcha This also opens JClaw's own files
AppleScript, shortcuts and Automator workflows run outside the sandbox. So does every app the agent opens. They can read everything you can, including JClaw's data and saved keys. Text on a web page or in a file may try to talk the agent into using them.
:::

It works only when you ask, and in tasks you made. It does nothing when someone else messages the agent, for custom agents, or for a command that **sandbox** confines. With **sandbox** on **Untrusted channels only**, that leaves the web chat and voice mode.

macOS asks for your permission the first time:

| The agent wants to | Give permission in |
|---|---|
| Control an app | The question macOS shows. Click **Allow**. |
| Click and type in apps | **System Settings**, **Privacy & Security**, **Accessibility** |
| Take screenshots | **System Settings**, **Privacy & Security**, **Screen & System Audio Recording** |

macOS names the app you started JClaw from, such as Terminal. If you have quit that app since, it may name Java instead. The question appears on the Mac's own screen, and the command waits until someone answers it.

### What the sandbox does not stop

- **The network**, unless **sandbox.network** is **Deny**. A command can send workspace files to any address. **Deny** also cuts off programs on your own machine.
- **Files outside your home folder** that your account can read.
- **Some local programs.** On Linux, a command may still reach a program such as LXD or Incus when your account may use it. On a Mac, it can still change app preferences and ask your keychain for items.
- **Harmful commands inside the workspace.** `rm -rf` still deletes files there.
- **Files that run later**, while the Main Agent's sandbox is off. Its commands can change your startup files, such as `~/.zshrc`, your login items, and programs in folders such as `~/.local/bin`. What they leave there runs later without a sandbox, and can then read JClaw's data. Turn the sandbox on to stop this.
- **An external disk or disk image on a Mac.** The sandbox protects JClaw's own folders less well there. Keep JClaw on your startup disk.

If one of these matters, do not give that agent the shell, or run JClaw in a container.

### Let a custom agent read a tool's folder

A tool installed in your home folder may not start for a custom agent. Add its folder to `shell.sandbox.homeReads`, for example `~/.local/share/uv`. Separate several folders with commas. The folders are read-only for every custom agent, and secret folders stay closed.

This setting has no control on the page. Set it through the config API, as shown in [Settings with no control](/guide#settings-security-source-only-controls).

### When commands are refused

JClaw refuses every command when it cannot start the sandbox. The message names the cause.

| Cause | What to do |
|---|---|
| **This host has no sandbox mechanism** | On Linux, install `bwrap`. Windows itself has no sandbox. See the sandbox section of `INSTALL.md`. |
| **JClaw cannot open a folder it protects** | Give JClaw's user access to the folder that the message names, with `chmod u+rwx`. |
| **An agent's workspace is a link** to a protected folder or to another agent's workspace | Replace the link with a real folder. |

### Linux kernel limits {#linux-kernel-limits}

With the sandbox off, two limits on the Main Agent's commands need a recent Linux kernel. One keeps commands from stopping other programs. The other keeps them away from some desktop programs, such as your display.

Linux 6.12 and later has both, and so do some older kernels that your distribution updated. Without them, commands still run, and JClaw writes one warning to its log. On an older kernel, **Every run** gives you the first limit. Add **Deny** for the network to get the second.

## Malware Scanners {#malware-and-virus-scanners}

JClaw can check each program inside a skill before it installs the skill. It sends only a fingerprint of the file, never the file. If any scanner knows the file as malware, JClaw refuses the skill.

All scanners are off by default. To use one, switch it on and enter its API key. Each row links to the page where you get a key.

## Settings with no control {#source-only-controls}

A few settings are not on the page. You set them with the config API while signed in:

```bash
curl -X POST http://localhost:9000/api/config \
  -H 'Content-Type: application/json' \
  --cookie 'PLAY_SESSION=…' \
  -d '{"key": "web_fetch.allowlist", "value": "example.com"}'
```

`web_fetch.allowlist` limits the websites that the `web_fetch` tool may read. `example.com` covers its subdomains too. It covers addresses on your own machine and home network too. When it is empty, agents can read any public website, and local addresses [when you ask](/guide/tools#browser-network).

:::gotcha A web page can trick an agent
Text on a page can tell an agent to send your data to another site. If an agent handles private data, set this list.
:::
