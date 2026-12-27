# Subagents

Until now, every chat turn has been one user talking to one agent. **Subagents** are the first way to break that 1:1 pattern. The agent you are chatting with can spawn child agents that do focused work on its behalf. Each child has its own conversation, its own model context, and its own tools. When it finishes, its final reply comes back to the parent, and to you.

Use a subagent when:

- The task is well-scoped and benefits from an isolated context. Examples: long research, exploratory work, anything that would otherwise crowd the parent's context window.
- You want to fan out work in parallel without blocking the main conversation.
- You want a separate transcript that is easy to inspect on its own.

This section covers the three spawn modes, the two context modes, the optional model override, the files a child can be given, the async-plus-yield pattern, the limits, and the five ways to inspect what a child did. It also covers what changes when a scheduled task starts the subagent, and how to follow a coding run while it works. Subagents are one of three "outside-this-turn" abstractions. [Tasks](/guide#tasks) and [Reminders](/guide#reminders) are the other two. For the side-by-side comparison, jump to [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders).

## The simplest case

You do not have to think about any of the parameters. Just ask:

> "Spawn a subagent to research nose trimmers on Lazada and Shopee, then summarize."

The parent agent picks sensible defaults: a new conversation of its own, no inherited context, blocking until done, with a 5-minute idle budget (or whatever `subagent.defaultRunTimeoutSeconds` is set to in Settings → **Subagents**). You will see the child appear on the [Chat](/chat) page as a row in the conversation's **Background** section (see [Background work](/guide#chat-background-work)). When it finishes, the parent reads its reply and continues.

The rest of this section is what you reach for when the defaults are not quite right.

## Spawn modes

Pick a mode based on **how you want the child's work surfaced**.

### `mode=session` (default)

The child runs in its own brand-new conversation. It shows up as a row in the **Background** section on the [Chat](/chat) page. The row expands to the latest lines of the child's own conversation. The parent waits for it to finish and reads its final reply as the tool result.

**Use when:** you want the child's conversation to be a first-class, navigable artifact you can come back to later. Examples: long research, code generation, multi-step tool work.

### `mode=inline`

The child's messages get folded into the parent's conversation as a collapsible block. You see a `Subagent: <label>` pill where the child ran. Click it to expand and read the entire nested transcript inline.

**Use when:** the child's work is part of the conversational flow and you want to read everything in one place without navigating away. Best for short, focused subtasks.

Inline needs a conversation to fold the child into. A [task fire](/guide#subagents-task-fires) has none, and neither does an eval capture, so there an inline request runs as `session` and the child never writes into one of your chats.

### `mode=async`

The child runs in the background. The parent gets control back immediately and can keep responding to you. When the child finishes (success, failure, or timeout), its row in the chat's **Background** section moves under **Just ended** with its outcome and, for a failed, timed-out, or stopped run, the reason. An announce card also lands in your conversation as the record. The parent acts on that result only if it ended its turn to wait for the run with `subagent_yield` (see [Async plus yield](/guide#subagents-async-yield)), or **wakeOnCompletion** is on in Settings → **Subagents**.

**Use when:** the child's work will take a while and you want to keep talking to the parent, or you want to fan out multiple children at once.

:::tip Quick defaults
- "Do this for me" → `session`
- "Do this in the background while we keep talking" → `async`
- "Show me what you did right here in the same chat" → `inline`
:::

## Context modes

Context modes control **what the child knows about the parent's history and tools**.

### `context=fresh` (default)

The child starts with an empty history and only its own configured tools. It knows what the `task` parameter tells it. Nothing else from your conversation leaks in.

**Use when:** the task is self-contained and you do not want parent context to bias the child. This is also the cheapest option because no summarization runs.

### `context=inherit`

Before the child starts, JClaw runs a brief summarization pass over the parent's recent turns. It injects the result into the child's system prompt. The child also gets the union of the parent's enabled tools and its own.

**Use when:** the child needs to pick up where the parent left off. For example: "spawn a subagent to keep working on the file we were editing", or "have a subagent extend the analysis we just did."

If the summarization call fails, JClaw falls back to `fresh` and notes the reason. The spawn still succeeds.

Inside a [task fire](/guide#subagents-task-fires) there is no conversation to summarize. The child still gets the union of tools, but no summary.

## Per-spawn model override

By default, the child runs on the same model as the parent. In a [task fire](/guide#subagents-task-fires), that is the model the task is pinned to, or the agent's model when the task has no pin. You can override the model for a single spawn:

> "Spawn a subagent on `ollama-cloud` with model `qwen3-coder` to refactor this function."

**Use when:** the child's task is better served by a different model than the parent's. Examples: a large-context model for research, a code-tuned model for refactoring, a cheap model for bulk classification. The override lives only on the child's conversation. The parent's model stays the same.

Only the **main** agent can name a model for a spawn. Any other agent cannot change the model it runs on, so its subagents always run on its own model. A spawn of theirs that names one is refused. To give one of your agents a different model, ask the Main Agent, or change it on its [Agents](/agents) page.

The parent's behavior settings (system prompt, granted tools when `context=inherit`) still apply. Only the model identity changes.

## Pictures, audio and video {#attachments}

A child sees only what its task says. A file name or a description in the task gives it no picture. To have a child look at a picture, or listen to a recording, ask for the file to be passed on:

> "Spawn a subagent to check the screenshot I just sent against our style guide."

The parent names the file in `attachments`. The child gets its own copy with its first message, as if you had uploaded the file to it. Its model then receives the file as any upload: a model without vision gets the caption, for example, and the [switches](/guide#agents-capability-pills) of the parent agent apply to the child too.

An entry in `attachments` is one of these:

- An attachment of this conversation, by its id or its `attachments/...` path.
- The path of a file in the agent's workspace, when the turn has a tool that opens files (`filesystem`, `documents` or `exec`).

Only pictures, audio and video can be passed on, within the size limits and the number of files that [chat uploads](/guide#settings-uploads) have. A guest's turn cannot pass on any file. `mode=inline` and `runtime=acp` take no attachments.

If one file cannot be delivered, no child starts, and the parent reads which file it was and why. So a child never runs without a picture it was meant to have.

## Async plus yield (the two-stage pattern) {#async-yield}

For long-running async work where the parent eventually needs the child's reply, pair `subagent_spawn` with the companion tool `subagent_yield`:

1. Parent calls `subagent_spawn` with `async=true, mode=session, task="..."`. It receives a `runId` immediately.
2. Parent does whatever else is useful. For example, it can talk to you, call other tools, or summarize the spawn intent.
3. When the parent needs the child's result, it calls `subagent_yield` with that `runId`. The parent's turn ends without emitting a final assistant reply. A turn can wait only on a run started from its own conversation. A `runId` from another conversation is refused, and the turn carries on. If you stop the turn while it makes this call, or the sender types `/stop`, the run is killed, with the reason "Killed because the parent turn was stopped", so it never wakes the conversation.
4. When the child terminates, JClaw delivers the child's reply back as the parent's next user-role message and resumes the parent's loop. The parent picks up the conversation seamlessly with the child's output as fresh user input. If you kill the run while the parent waits, with `/subagent kill`, **Kill** on the [Subagents](/subagents) page, **Stop** on its row in the chat's **Background** section, or **Stop generating** in the subagent's own conversation, the parent picks up at once. Its next input is the announce card of the killed run, with the reason, so it can tell you or carry on without the run.

:::note
Without `subagent_yield`, web chat shows the result in the **Background** section and as an announce card in the transcript. On Telegram, Slack or WhatsApp it also arrives as a message in the chat. The parent reads it as something it already said, so it can talk about the result later, but it does not act on it by itself. With yield, the announce card is the parent's next input. Use yield when you want the parent to keep working with the result.

To have every background run wake the parent when it ends, turn on **wakeOnCompletion** in Settings → **Subagents**. Then a run the parent did not wait for lands as an announce card that is the parent's next input, as with yield, and the parent's reply is what reaches Telegram, Slack or WhatsApp. A run you kill still wakes nobody. Whenever a result wakes the parent, the parent first finishes what it is doing and answers any message you sent before the result arrived. It then reads each result in a turn of its own, in the order they arrived. The chat shows each card where the result arrived, even when the parent reads it after the reply it was writing then. If the parent reads a result with `subagent_yield` before it is woken for it, it is not woken again, so it answers each result once. If the wake is dropped, because the parent's queue of waiting messages is full or you stop a voice turn, the result reaches Telegram, Slack or WhatsApp as it would with the switch off, and the parent reads it in its next turn.
:::

**Groups and guests.** A background result reaches the chat word for word, before the parent sees it. So `async=true` runs in the background only when the owner reads the chat alone: web chat, or the owner's private chat on a channel. In a group, or in a chat with anyone other than the owner, the child runs in the foreground instead. The parent gets the reply with a `note` and writes the answer itself. A subagent's own turn runs `async=true` in the foreground in the same way, because nothing would read a background result there. A `tasks` batch still runs in parallel there. If a background run fails anywhere except the owner's private chat, the chat gets "A background task did not finish. Ask me if you want the details." instead of the error.

**Batch fan-out.** `tasks` starts one async child per entry in a single call. An entry is a task string, or an object `{task, label, attachments}` that gives that child its own label and files. Mode, context, runtime, model, and run timeout apply to the whole batch. `attachments` beside `tasks` go to every child, except one whose entry has its own `attachments`: that child gets only those, and none when its list is empty. One file that cannot be delivered refuses the whole batch. The call returns `run_ids` at once, plus `skipped` for any child that failed to start. Collect the batch with one `subagent_yield` call: pass `runIds`, or pass `all: true` for every uncollected async child in this conversation, whether it came from `tasks` or from `async=true`. A batch collect does not suspend the turn. It waits for every child and returns `{results: [...]}` inline, with each child's `run_id`, `status`, and whole `reply`. A child it was already waiting for when it ended posts no announce card and sends nothing to the chat. A run id that was already collected returns its saved reply again when the run belongs to this conversation. Any other unknown id comes back as `UNKNOWN` without failing the rest. `all: true` with nothing left to collect says so in a `note`, and lists this conversation's ten newest finished runs under `finished` (id and status only), so the parent can read back a reply that never reached it. If the turn stops while the collect waits (you press Stop, or the chat page closes), the wait ends at once and every child stays collectable by the next `subagent_yield`. A `subagent_yield` with one batch child's `runId` waits for that child the same way and returns its result inline, without suspending the turn.

**Inside a subagent.** A subagent's own turn never ends to wait for a run, because nothing would resume it. There, `async=true` runs in the foreground (see **Groups and guests** above), and `subagent_yield` with a `runId` waits only for a `tasks` batch child and returns its result inline. For a run that has already finished it returns the saved result. For any other run it answers that a subagent cannot wait on that run from its own turn, and the run's announce card is left as it was. If a subagent's turn still ends waiting on a run, the subagent is recorded as failed with the reason "The subagent stopped its turn to wait for another run and gave no reply."

**Inside a task fire.** A fire has no conversation to resume, so an `async` spawn there is collected inline too. `subagent_yield` with its `runId` waits for the child and returns the same result a blocking spawn would, and the fire carries on without an announce card. A task fire needs the `runId` and refuses a `conversationId` alone, and `all: true` collects every uncollected async child of the fire. Neither inline collect uses yield's `timeoutSeconds`; each child is bounded by its own run timeout.

A run that a fire starts also has a different owner and a different lifetime. The next section covers both.

## Subagents inside a task fire {#task-fires}

A [task](/guide#tasks) can tell its agent to spawn subagents. When the task fires, the agent starts them the same way it does in a chat. A fire runs outside any conversation, though, and that changes four things.

### The run belongs to the task run

A run that a chat starts is filed under that chat. A run that a fire starts is filed under that fire's **task run**. It has no parent conversation, so no chat shows it: it gets no row in a chat's **Background** section and no announce card.

You find it in these places:

- **The task run's trace panel.** Expand the task on the [Tasks](/tasks) page and click the run. The spawn call and its result are part of the trace. A coding run is also listed at the top under **Coding runs**, with its log.
- **The [Dashboard](/).** The **Recent Activity** panel has a **Coding runs** view. A run that a task started shows *task NAME* there. This view lists coding runs only.
- **The [Subagents](/subagents) page.** The run's row shows *task NAME* in the **Conversation** column.

### The run is deleted with the task run

A task run owns the runs it started, the same way a chat owns the runs it started. When the task run goes, JClaw deletes its subagent runs with it. A task run goes in four ways:

- You delete the task.
- You click **Reset stats** on the [Tasks](/tasks) page, which deletes finished run history.
- The task fires again and its oldest run drops out of the [10 most recent](/guide#tasks-retention).
- The retention sweep removes a finished task.

Deleting a run removes its record, its transcript, and the temporary agent that was made for it. JClaw first stops a run that is still going. Two things stay: the folder a coding run worked in, and any agent of your own that the run handed work to through [`agent_spawn`](/guide#subagents-agent-spawn).

:::note
This keeps task history bounded. A task that starts a subagent on every fire does not leave one run behind for each fire. It also means a run's log does not outlive its task run. To keep a result, have the task write it to a file or deliver it to a channel.
:::

### What behaves differently

| Setting | In a chat | In a task fire |
|---------|-----------|----------------|
| `mode=inline` | Folds the child into the conversation. | Runs as `session`, because there is no conversation to fold the child into. The agent gets the same reply, with a `note` that says the mode changed. |
| `context=inherit` | Summarizes the parent's recent turns and grants the union of tools. | Grants the union of tools only. There are no conversation turns to summarize. |
| Default model | The model the parent conversation is on. | The model the task is pinned to, or the agent's model when the task has no pin. |
| Tools | The child agent's own tools. | The same, cut down to the task's tool list when the task has one. The list follows a child of that child too. |
| `async=true` | The outcome shows in the chat's **Background** section and as an announce card, or returns through `subagent_yield`. | `subagent_yield` waits and returns the result inline. See [Async plus yield](/guide#subagents-async-yield). |

### Trust follows the task

A task's tool list limits JClaw's own tools. It cannot limit what an [external coding harness](/guide#subagents-acp-harness) does once it runs, because the harness is a separate program. To stop a task from starting one, leave `subagent_spawn` out of its tool list.

A child that a fire starts is trusted as much as the fire is, and no more. The fire's trust comes from the task's **Origin**, the channel the task was created from. See [Editing a task's instructions](/guide#tasks-editing-a-task-s-instructions). A task created from Telegram therefore cannot gain your web chat's trust by spawning a subagent.

## External coding harness (`runtime=acp`) {#acp-harness}

By default, a child runs on JClaw's own native agent loop. You can instead delegate the child to an **external coding harness**. That is a standalone CLI agent such as [Pi](https://github.com/pi-labs/pi), Claude Code, or the Codex CLI. Pass `runtime:"acp"` to do this. JClaw launches the operator-configured harness command as a subprocess and captures its output as the child's reply. How the two talk is set by `subagent.acp.mode`: **batch** (the default) hands the `task` over on stdin and reads stdout when the harness exits. **json** streams the harness's line protocol as it runs. **rpc** opens a bidirectional session so the harness's mid-run permission prompts route through JClaw's approval gate (a harness that cannot do that falls back to one-way streaming). A harness that speaks ACP natively over stdio is driven over that protocol directly, whichever mode is set.

**Use when:** the child's job is better handled by a purpose-built coding agent with its own tools and sandbox than by JClaw's native loop. For example: a large refactor, or a repo-wide edit you would rather run through Pi.

### Operator setup

1. **Point JClaw at the harness binary.** Set `subagent.acp.command` (Settings → **Coding**, or a config key) to the harness command. Use an **absolute path** so it resolves regardless of the server's working directory:

   ```text
   subagent.acp.command = /usr/local/bin/pi
   ```

   The command is whitespace-split into an argv, so fixed flags are fine (`/usr/local/bin/pi --headless`). It is read from config **only**, never from the model. This is why a subagent cannot steer JClaw into running arbitrary shell.

   Alongside it, `subagent.acp.harness` names the adapter for that CLI: `pi`, `claude`, `codex`, `gemini`, `opencode`, `antigravity`, or `generic` (the default). And `subagent.acp.mode` picks `batch` (the default), `json`, or `rpc`. Both are checked up front when a spawn is attempted. A value outside those sets refuses the spawn with an error naming the allowed values, rather than silently falling back. Settings → **Coding** can also auto-detect the harnesses installed on the server and fill in the command and adapter for you in one click. Settings → **Coding** also has an **acp.mode** control for `subagent.acp.mode`, with the choices *batch (default)*, *json* and *rpc*.

   **Claude Code's permission mode.** JClaw starts Claude Code in its `bypassPermissions` mode for every coding run, whatever your own Claude Code settings say. In that mode it asks no one before an action and runs no auto-mode review. The run's limit is JClaw's sandbox around it (see [Sandboxing coding runs](/guide#subagents-sandboxing-coding-runs-opt-in)), which keeps JClaw's secret folders hidden whatever **acp.sandbox** is set to. Over native ACP, JClaw switches the session into the mode before the task reaches it. A Claude Code that does not offer the mode, because a setting such as `permissions.disableBypassPermissionsMode` turns it off, fails the run and says why; the run never falls back to another mode. With `claude -p` it is the `--permission-mode bypassPermissions` flag. When JClaw runs as root, as it does in its Docker image, it also sets `IS_SANDBOX=1` for Claude Code, which otherwise refuses this mode to root. The run's log names the mode as a **Step** line near the top, and Settings → **Coding** shows it under the command.

   Without it, a run took on your own default mode. Measured on 2026-12-18 with auto mode through Ollama Cloud, its safety reviews ran on the coding model itself, since Claude Sonnet 5 is not served there. They cost more input tokens than the work they reviewed, and once they failed, every action but a file edit was denied.

   **Permission flags.** In `json` and `rpc` modes, JClaw appends `subagent.acp.permissionArgs` to the command, split on whitespace. No adapter adds flags of its own: Claude Code's former `--allowedTools` list restricts nothing in `bypassPermissions`. The value `none` sends no flags at all. `subagent.acp.permissionArgs` has no Settings field; set it with `POST /api/config`. `batch` mode and harnesses driven over native ACP get no permission flags.

   **Optionally, pick the model the harness runs with.** By default, the harness uses its own default model and its own login. The `acp.model` picker in Settings → **Coding** (`subagent.acp.modelProvider` / `subagent.acp.modelId`) pins it to one of your configured providers' models instead. A per-spawn `modelProvider` / `modelId` on `subagent_spawn` ("run this through Codex on `ollama` with `qwen3-coder`") overrides that for one run. Only the Main Agent can name one. Another agent's coding runs use the `acp.model` setting, or the harness's own model when that is not set. How the override reaches the harness depends on the CLI: **Claude Code** gets `--model` plus the `ANTHROPIC_BASE_URL` / `ANTHROPIC_AUTH_TOKEN` environment pointed at the provider (so the endpoint must speak the Anthropic Messages API; Ollama and OpenRouter do). **Codex** gets `-m` plus an inline `model_providers` config block naming the provider's endpoint. **Pi** and **Gemini CLI** take the model only, so a provider override is refused for them. **opencode** and custom commands take neither and refuse any override. A model id that starts with `-`, which the harness could read as an option, or that has a space in it is refused. Pass `modelId` alone to change only the model and keep the harness's own endpoint and login. The run's log records the override as a **Step** line near the top. When you named a folder, the folder line comes first.

2. **Grant the spawning agent the `acp` capability.** The harness runs as an external process *outside* JClaw's tool gating and workspace confinement. For that reason it is a privileged capability. The **main agent** may always request it. A **custom agent** must have its **ACP External Harness** switch turned on, on its [Agents](/agents) page. Without the grant, an `acp` spawn is refused on permission. The gate is on the *spawning* agent, so a confined custom agent cannot break out by delegating to `acp`.

3. **Spawn with `runtime:"acp"`.** From chat, just ask the agent to delegate to the harness. For a background run, the agent emits:

   ```json
   subagent_spawn { "runtime": "acp", "async": true, "task": "..." }
   ```

   `async:true` returns a `runId` immediately, and the run's outcome shows in the chat's **Background** section when the harness finishes. Drop it for a blocking run.

   To work in a folder you choose, or to continue in one from an earlier run, name the folder. See [Where coding output lands](/guide#subagents-where-coding-output-lands).

### Watching a coding run {#coding-run-log}

A coding run keeps a **log**: one line for each step, in order. You can open it in two places, and it reads the same in both.

- **On the [Tasks](/tasks) page.** For a run that a task started, open the task run's trace panel. The log is at the top under **Coding runs**.
- **On the [Dashboard](/).** In the **Recent Activity** panel, switch to the **Coding runs** view and click a run's name. The **Coding run log** panel opens.

In [Chat](/chat), a coding run that a conversation started has a row in that conversation's **Background** section. Expand the row to see its latest 50 steps, one line each, and click **Open full run** to open the run's own conversation, which holds every step. In the row, a tool step is labeled with the first word of its line, such as **Read** or **Edit**, instead of **Tool**, and `(completed)` is left off.

The header shows `Coding run #ID` and the status: **Running**, **Completed**, **Failed**, **Timed out**, or **Killed**. Each line below it has a label:

| Label        | What it is                                                                                                   |
|--------------|--------------------------------------------------------------------------------------------------------------|
| **Step**     | Something JClaw did to set the run up: the folder it opened when you named one, a model override, Claude Code's permission mode, or an approval. |
| **Tool**     | A tool the harness used, with the file it touched and how the call ended. For example: `Write notes.txt: /Users/you/coding/demo/notes.txt (completed)`. |
| **Message**  | Text the harness wrote back.                                                                                 |
| **Thinking** | The harness's reasoning, when it reports any.                                                                |

A harness can announce a tool call before it has the details, so one call can show twice: first as a short line marked `(pending)`, then as the full line when the call ends. A **Diff** or **Error** line appears when the harness reports one.

A run that did not complete shows the reason at the bottom. While a run is going, **Kill** stops it. JClaw asks you to confirm, then force-terminates the harness.

How much the log holds depends on how JClaw talks to the harness. Over ACP, and in `json` and `rpc` modes, the harness reports its steps as it works, and each one becomes a line. In `batch` mode the harness reports nothing until it exits. The log then holds only JClaw's own steps, and the reply comes back as the run's result.

### Bounds and failure

- **Wall-clock ceiling.** The harness is bounded by `subagent.maxWallClockSeconds` (default **1800**, which is 30 minutes). A harness that overruns is force-killed (`destroyForcibly`), and the run records `TIMEOUT`/`FAILED`. Set it to `0` to wait indefinitely. This is not recommended for an unattended instance.
- **Output cap.** Captured stdout is bounded. A harness that floods stdout is truncated rather than allowed to exhaust memory.
- **Non-zero exit.** If the harness exits non-zero, the spawn is `FAILED`, and the harness's stderr is the failure reason.
- **No folder.** If JClaw cannot create the run's folder, the run is `FAILED` before the harness starts. The reason names the folder. When JClaw was making a new folder, it also tells you to check **acp.workdir**. JClaw never runs the harness in another folder instead.
- **Approval.** Launching a coding harness is an action the approval gate holds. A run that starts from your own web chat or voice mode passes. A run from any other origin follows [Tool Approvals](/guide#settings-tool-approvals). If the gate refuses it, the run is `FAILED` before the harness starts.

A failed run gives its reason in three places: in the log, on the [Subagents](/subagents) page, and in the result the parent agent gets back, so the agent can tell you why. A run that fails before the harness starts is still a coding run. The **Coding runs** views list it, and its log holds the reason.

:::gotcha
`runtime:"acp"` needs `subagent.acp.command` configured *and* the spawning agent to hold the `acp` grant. A spawn that clears the permission gate but finds no configured command is refused with a message telling the operator to set the key.
:::

### Coding runs that edit JClaw's own files {#edit-jclaw}

An agent can ask for a coding run that works in JClaw's own folder instead of a folder of its own, for example to fix a bug in JClaw. It does this with `editJclaw: true` on `subagent_spawn`. Such a run never starts without your answer: JClaw asks you every time, whatever [Tool Approvals](/guide#settings-tool-approvals) is set to, and your answer covers that run only.

JClaw asks only in the web chat, in your own conversation, while the page is open. It does not ask when the request comes from a task, a subagent, a channel such as Telegram, voice mode, a hosted app or the API. It also does not ask when the conversation has read outside content, such as a web page or a file, because that content could have written the request. Start a new conversation to ask again. And it does not ask when the coding-run sandbox cannot start on this computer: Settings › **Coding** shows why. When the sandbox starts but cannot confine this run, for example because `~/.claude` is a link into a folder the run may not read, JClaw does not ask either, and the message in the chat says what is wrong.

JClaw also never asks in three more cases. On Linux, the run's sandbox cannot stop it from making a `.git` folder in JClaw's folder, or from creating a file or folder it may only read while that does not exist yet, and a coding harness installed in your home folder, or the Node.js it runs on, cannot start in it. When JClaw's folder is not a Git checkout, as on an installed bundle, Git cannot show you what the run changed, and a bundle holds no source code to fix, only the files JClaw runs. And while JClaw runs in DEV mode (`./jclaw.sh --dev start`), it loads changed code at the next request, so the run's edits would run inside JClaw before you read them. So these runs need JClaw on a Mac, run from a Git clone and started in production mode (`./jclaw.sh start`).

What the run can reach depends on **acp.sandbox** in Settings › Coding when you approve it and when it starts:

- When **acp.sandbox** is *Off*, the default, or *Untrusted channels only*, the run works on JClaw as a developer does. It can read and change everything in JClaw's folder, `.git/`, `.claude/`, the agents' workspaces, `tmp/` and the build folders included, and everything outside it that your account can write. Only JClaw's `data/`, `certs/` and `logs/` folders, its backups and the folders where it keeps skill and MCP server credentials stay hidden. So the run can make a worktree, build JClaw, run its tests and commit, as a developer's session does.
- With **acp.sandbox** set to *Every run*, a stricter fence keeps the run's changes uncommitted for you to review, as described below.

The run gets the developer's reach only when **acp.sandbox** was not *Every run* both when you approved it and when it starts. If you set it to *Every run* while a request waits, or change it from *Every run* after you approved one asked under the stricter fence, the run starts behind the stricter fence.

When JClaw asks, a prompt docks above the message box, headed **Approve a coding run that edits JClaw**. It states the fence the run would get. With the developer's reach, **Can write** names everything in JClaw's folder except the hidden folders, flags those whose changes reach past the run (`.git/`, `.githooks/` and `.claude/`, which your own Git commands and Claude Code sessions run hooks from, `conf/`, `lib/` and `precompiled/`, which JClaw loads when it next starts, and the agents' workspaces), and says it can write outside JClaw's folder too. With the stricter fence, the prompt shows:

- the agent, the coding harness and the **Task**, with the whole task further down;
- **Can write**: everything in JClaw's folder except what follows. Folders that something outside the run uses, such as `conf/`, which JClaw reads when it next starts, are listed under **Used outside this run**. The prompt also names what the run can write outside JClaw's folder: the coding harness's own settings, such as `~/.claude` for Claude Code, and the temporary folders;
- **Read only**: `.githooks/`, `bin/policy-guard.mjs`, `bin/jira-release.mjs`, `bin/select-tests.mjs`, `lib/`, `precompiled/`, `frontend/node_modules/`, `public/spa/`, `public/apps/`, `.sandcastle/node_modules/`, `.mcp.json`, `.agents/`, `.vscode/`, `.idea/`, `frontend/.env`, `.gradle/`, `build/`, `tmp/` and `frontend/.nuxt/`, those that exist. Everything else Git ignores in JClaw's folder is read only too, such as the sidecars' Python environments. This covers what exists when you approve the run: a file or folder made after that where Git ignores it can still be written, unless it is on the list above, and Git does not show it among the run's changes, so your review will not catch it. These paths can number 90 or more, so the prompt does not list them: one line says how many there are. That line also names the test-result folders, such as `test-result/` and `frontend/test-results/`, which Git ignores but the run can write. The folders that stay hidden are not counted. The run cannot commit, change your Git hooks or settings, change the settings and hooks Claude Code runs in this folder, or change the code that JClaw, your Git hooks, your next build and your browser load. It also cannot make or change a `.git` folder or file anywhere in JClaw's folder, but it can move in a folder that holds one, or make a Git repository without one (a bare repository). Before you run Git inside a folder the run added, check that it holds no repository. Its Java build writes to a folder of its own, so it can still compile JClaw's Java code. `tmp/` and `frontend/.nuxt/` stay as they are and the run cannot write them, so it cannot run JClaw's Java tests. It cannot run the web interface's tests either, because they write into `frontend/node_modules/`. Its changes stay uncommitted for you to review;
- **Stays hidden**: JClaw's `.git/`, `.claude/`, `data/`, `certs/` and `logs/` folders, the agents' workspaces, JClaw's backups, and `~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.config/gcloud`, `~/.kube` and `~/.netrc` in your home folder. The run can neither read nor change them. `logs/` stays hidden because logs written before JClaw began hiding secrets in them can still hold passwords or keys.

The run can still change files that JClaw or your own tools use before you have reviewed its changes, such as the sidecars' code in `sidecar/`, which JClaw starts when a tool needs one, `jclaw.sh`, which a restart runs, `public/`, which JClaw serves, and, with Claude Code, your own `~/.claude` settings. Approve only a task you trust, and review what the run changed before you restart JClaw. A change to `~/.claude` is outside JClaw's folder, so it does not appear among the run's changes, and Claude Code applies a new hook there at once: after a run, check `~/.claude/settings.json` for hooks you did not add.

Press **Approve** to start the run, or **Decline** to refuse it. If you do not answer by the time the prompt shows, the run does not start. The wait is set by `telegram.approval.timeout-seconds`, five minutes unless you change it. The run always starts inside a sandbox: with `subagent.acp.sandbox` off, the coding runs' fence, which keeps JClaw's secret folders hidden.

When an agent asks for several runs in one turn, the prompt shows **Request 1 of 2**, and the requests dock one at a time, oldest first, together with any question an MCP server asks you. On a short screen, such as a phone held sideways, the prompt takes the place of the message box until you answer it.

Each request leaves a record in the conversation, which says what came of it:

- **Waiting for you**: the request still waits for your answer.
- **Approved**: you approved it, and the record links to the coding run it started.
- **Did not start**: you approved it, but the run could not start. The record says why. Nothing changed.
- **Declined**: you declined it. Nothing started.
- **Lapsed**: nothing started, because you did not answer in time, the turn stopped, or JClaw restarted before you answered.
- **Not asked**: JClaw did not ask you, for one of the reasons above. The record says which.

With **acp.sandbox** set to *Every run*, a run you approve here leaves its changes uncommitted for you to review. To have it work on JClaw as a developer does, in a worktree with its build, tests and commits, set **acp.sandbox** in Settings › Coding to *Off* and ask again: see [Sandboxing coding runs](/guide#subagents-sandboxing-coding-runs-opt-in). The prompt and the agent both tell you so.

## Handing work to another agent: agent_spawn {#agent-spawn}

`subagent_spawn` runs a helper copy of the calling agent. To give a task to a different agent, one you made on the [Agents](/agents) page, the agent calls `agent_spawn` with that agent's name and the task. It waits for that agent's reply. Use it to keep specialists small: each one has its own short prompt and its own tools, and `main` passes work to whichever one fits.

**Who can reach whom.** `main` has `agent_spawn` by default. It is off for every other agent until you switch it on under **Tools** on that agent's [Agents](/agents) page. `main` can hand work to any of your other agents, and any agent you switched it on for can hand work to any other one. No agent can hand work to `main`, to itself, to a disabled agent, or to an agent JClaw runs for itself (`__loadtest__`, `__loadtest_tools__`, `__evaltest__`). The tool's description lists the agents the caller can reach, each with the description you gave it on the Agents page. A subagent cannot hand work to anyone: only an agent can. One agent can be handed work more than once in the same chain. For example, `legal` hands work to `finance`, and `finance` asks `legal` to confirm a point while the first `legal` is still waiting. Each visit starts in a new conversation that holds only its own task.

**No tool comparison.** The agent that takes the task works with its own tools, its own model, and its own prompt. It can use a tool the caller does not have. For example, `main` can hand a video to an agent that has `generate_video` turned on, while `main` has it off. Nothing is copied onto the agent that takes the task.

**Its own conversation.** The task runs in a new conversation of that agent's own. That conversation holds only the task the caller wrote, so the caller has to put everything needed into the task. The reply comes back to the caller as the other agent's output: JClaw treats it as outside content, as it treats a web page.

**Trust carries over.** The new conversation takes the caller's channel, so JClaw judges its tool calls as it judges the caller's turn. In a task fire, the agent that takes the task is limited to the task's tool list too. What the caller had read carries over as well. If the caller's conversation had read outside content before it handed the task on, such as a web page, a change the other agent makes to its own workspace files in the new conversation waits for your approval (see [Workspace file contents](/guide#agents-workspace-file-contents)). The same goes for a message the caller sends it with `conversation_send`. A hand-off from a task fire always counts this way, because JClaw does not record what a task fire read. `agent_spawn` is never offered on a turn that a guest drove or that a group reads: a non-owner on Telegram or WhatsApp, a Slack binding with no owner saved, or a hosted app.

**Seeing and stopping it.** Each hand-off is a run on the [Subagents](/subagents) page. Its **Parent** column names the caller and its **Child** column the agent that took the task. **Kill** stops it, and so does `/subagent kill`. Deleting the run never deletes your agent.

**Files.** A file the other agent saves stays in that agent's workspace. The result carries a `files_url`, and the caller links a file as `files_url` followed by the file's path, for example `/api/agents/7/files/out/clip.mp4`. Chat shows that link as a file button.

**How far a chain can go.** `subagent.maxDepth` does not limit hand-offs. Instead, every hand-off a turn starts, and every hand-off under it, counts toward one budget: `subagent.maxHandOffs`, 10 by default. When the budget is used up, the next hand-off is refused, and the agent replies with what it has. An agent that was handed work can still start its own subagents, under the usual `subagent.maxDepth`.

## Recursion limits

To stop a subagent from spawning grandchildren that spawn great-grandchildren, JClaw enforces three caps. All are runtime-configurable in the **Subagents** section of the [Settings](/settings) page, and all fail closed. A spawn that would breach the cap is refused with a clear error before anything is created.

| Setting key                     | Default | Meaning                                                          |
|---------------------------------|---------|------------------------------------------------------------------|
| `subagent.maxDepth`             | 1       | How deep the parent → child → grandchild chain can go.           |
| `subagent.maxChildrenPerParent` | 5       | How many concurrently-running children a single parent can have. |
| `subagent.maxHandOffs`          | 10      | How many `agent_spawn` hand-offs one turn can start, counting every hand-off down the chain. |

A depth limit of `1` means the top-level agent can spawn children, but those children cannot spawn further children. Bump it for explicit fan-in patterns. Keep it conservative for runaway protection.

[`agent_spawn`](/guide#subagents-agent-spawn) shares `subagent.maxChildrenPerParent`: a hand-off and a subagent count together toward the parent's running children. It does not share `subagent.maxDepth`. An agent that was handed work counts as a top-level agent, so at the default depth of `1` it can spawn subagents, and those subagents cannot spawn more. `subagent.maxHandOffs` limits hand-offs instead.

The same Settings section also holds `subagent.defaultRunTimeoutSeconds` (default 300) and `subagent.defaultYieldTimeoutSeconds` (default 300). These are the fallbacks for a spawn or yield that omits its own timeout. Its **wakeOnCompletion** switch (`subagent.wakeOnCompletion`, off by default) makes every background run wake the parent when it ends (see [Async plus yield](/guide#subagents-async-yield)). The section also holds an optional global subagent model (`subagent.modelProvider` / `subagent.modelId`) that pins every child to one model instead of inheriting the parent's; an agent that `agent_spawn` hands work to always runs on its own model. The harness command and its model override live in Settings → **Coding**.

## Inspecting what a child did

Five surfaces exist, each with its own audience. A coding run has one more, its log. See [Watching a coding run](/guide#subagents-coding-run-log).

### 1. The announce card (in [Chat](/chat))

This lands in your conversation when an `async` subagent terminates. For a run the parent ended its turn to wait for with `subagent_yield`, or any `async` run while **wakeOnCompletion** is on, the card is the parent's next input. A run nobody waited on also shows its outcome in the chat's **Background** section (surface 5). The card shows the label, the terminal status (`COMPLETED`, `FAILED`, `TIMEOUT`, or `KILLED` for a run the parent waited on with `subagent_yield`), and the child's reply rendered as markdown. It includes a "View full →" link. That link opens the child's full transcript in the standard chat viewer, read-only, because the child is no longer accepting input.

If the child's reply was cut off by the model's output budget, the announce card shows a small amber *"Reply was truncated by the model"* marker. That marker tells you the summary is not complete.

### 2. The [Subagents](/subagents) page

This page lists every run (`RUNNING`, `COMPLETED`, `FAILED`, `KILLED`, `TIMEOUT`), across all parent agents. Filter by parent agent, status, and start time. Each row links to the child's transcript. Use this page when you want a fleet view across multiple parents and time ranges.

The **Conversation** column shows the conversation each run was spawned from. It is a link that opens that conversation in [Chat](/chat). By default, the list is sorted by that column, so runs from the same conversation sit together under a *Conversation #ID* header row, newest conversation first and newest run first within it. The order comes from the server, so the grouping holds across pages. A conversation whose runs spill onto the next page repeats its header at the top of that page. Clicking another column header sorts by that column instead and shows the plain, ungrouped list. Click **Conversation** to group again.

A run that a task fire started has no conversation. Its row shows *task NAME* instead, and these runs sit together under a *No parent conversation* header.

To see only one conversation's runs, either click the funnel button beside an id in the Conversation column, or type `parentConversation:ID` in the filter bar. A *Conversation #ID* chip beside the bar shows the active conversation filter, and its **×** clears it. Removing the `parentConversation` token from the bar clears it too. Opening the page from a chat's subagent link applies the same filter. **Delete all matching** honors it and deletes only that conversation's terminal runs.

A note under the search box says when results can be missing, because JClaw is rebuilding its [search index](/guide#conversations-and-channels-filtering-and-search) or could not. While it is rebuilding, **Delete all matching** with a text search waits until your search has run again on the rebuilt index.

Deleting a run, alone or in bulk, removes its record, its transcript, and the temporary agent that was made for it. A run that is still `RUNNING` is skipped, so kill it first. Three things are never deleted with a run:

- An agent of your own that the run handed work to through [`agent_spawn`](/guide#subagents-agent-spawn).
- A chat that an inline run wrote into.
- The folder a coding run worked in.

### 3. The `/subagent` slash command (in [Chat](/chat))

This is the operator surface for subagent runs. `list` covers the current conversation. `history` covers only runs the current agent spawned. `info`, `log`, and `kill` address any run on the instance. Five subcommands:

| Command                  | What it does                                                                   |
|--------------------------|--------------------------------------------------------------------------------|
| `/subagent list`         | Show running and recently-terminal runs spawned in the current conversation.   |
| `/subagent info <id>`    | Detail block for one run: status, mode, context, started/ended, outcome.       |
| `/subagent log <id>`     | First ~50 events for a run, oldest first (spawn, complete, error, kill).       |
| `/subagent kill <id>`    | Cooperatively cancel a running child.                                          |
| `/subagent history <id>` | Inline render of the child's transcript (capped to ~20 messages, 500 chars).   |

On a channel, `/subagent` answers *Only the operator can use this command.* to anyone the channel cannot prove is you: a Telegram group member who @mentions the bot, a WhatsApp sender other than the WhatsApp-Web binding's owner number (on the Cloud API, every sender), anyone but the owner on a Slack binding, and everyone (you included) on a Slack binding with no owner configured. Web chat is always you.

The replies to `/subagent info` and `/subagent history` hold words the child agent wrote, so the chat you run them in counts as having read them, on the web too. After that, a change the agent makes to its own workspace files from that chat waits for your approval (see [Workspace file contents](/guide#agents-workspace-file-contents)).

### 4. The `conversation_history` tool

The parent agent itself uses this to recall what a previous child did. Given the run id, this returns the full message list (role, content, tool calls and results, timestamps) for a child conversation. It is useful when the parent wants to summarize across multiple historical runs, debug its own delegation pattern, or splice intermediate results into a follow-up turn. The calling agent must be the run's parent. In a chat that other people read, such as a guest's Telegram chat or a group, it reads only a run started from that chat.

### 5. The Background section (in [Chat](/chat))

The **Background** section of the chat's activity panel lists the runs the current conversation spawned, beside its coding runs, scrapes and task runs. Each row shows the run's label, its status and how long it has been running, with **Stop** to kill it. A run that ends moves under **Just ended** with its outcome and reason, and leaves once it has been in view for 10 seconds. Expand a row to read the latest lines of its transcript, and click **Open full run** for the whole conversation. The **Subagents** link after **View all:** opens this conversation's runs on the [Subagents](/subagents) page. See [Background work](/guide#chat-background-work).

## Quick reference

```text
subagent_spawn
  task              string   instruction for the child (required unless tasks is given)
  tasks             array    batch fan-out — one async child per entry (a string or {task, label, attachments}), returns run_ids (session mode only)
  label             string   short display name
  attachments       string[] pictures, audio or video for the child: this conversation's attachments, or workspace paths (session mode, native runtime only)
  mode              string   "session" (default) | "inline" | (async via async=true)
  context           string   "fresh" (default) | "inherit"
  runtime           string   "native" (default) | "acp"
  folder            string   acp only: the folder the harness works in; an existing name continues there, a new name creates it
  editJclaw         bool     acp only: run in JClaw's own folder once you approve it in the web chat (single task only)
  modelProvider     string   main only: override child's provider (acp: points the harness at that endpoint — claude/codex only)
  modelId           string   main only: override child's model (acp: replaces the harness's own default model)
  async             bool     return run id immediately (session mode only)
  runTimeoutSeconds int      idle budget (seconds of inactivity), default subagent.defaultRunTimeoutSeconds (300)

agent_spawn
  agent             string   the exact name of the agent to hand the task to (required)
  task              string   everything that agent needs; it sees nothing else (required)
  label             string   short display name
  runTimeoutSeconds int      idle budget (seconds of inactivity), default subagent.defaultRunTimeoutSeconds (300)

subagent_yield
  runId             string   the run id from a prior async spawn; a tasks batch child is waited for inline (in a subagent's own turn, the only kind waited for)
  runIds            string[] collect a whole batch — waits for all of them, returns results inline
  all               bool     collect every uncollected async child (tasks or async=true) of this conversation or task
  conversationId    string   alternative to runId — the child conversation id
  timeoutSeconds    int      resume budget when the yield ends the turn, default subagent.defaultYieldTimeoutSeconds (300); 0 disables

conversation_history
  runId             string   required
  limit             int      1–200, default 50
  beforeMessageId   string   pagination cursor
```

## Tips and gotchas

:::gotcha
`async=true` requires `mode=session`. Inline mode embeds child messages directly. If the runtime returned control before the child finished, it would leave a half-written nested block dangling. The runtime rejects the combination with a clear error.
:::

:::note
A child is always a fresh clone of the parent's agent. To hand a task to a specific agent from your [Agents](/agents) page, the parent calls [`agent_spawn`](/guide#subagents-agent-spawn) with that agent's name. `subagent_spawn` refuses `agentId` and says so.
:::

:::gotcha
`context=inherit` costs an extra model call for the summarization pass before the child even starts. It is not free. Use it when you need it.
:::

:::gotcha Truncation
If the child's reply ends abruptly with a "Reply was truncated by the model" marker, the prompt fed into that turn was so large it left the model with very little output budget. Try a model with a bigger context window, or break the task into smaller pieces.
:::

:::note
A killed run gets no announce card unless the parent was waiting for it with `subagent_yield` (see [Async plus yield](/guide#subagents-async-yield)). Otherwise the `/subagent kill` response *is* your confirmation, so "Killed by operator" does not show twice.
:::

:::tip Scoping
Every subagent run belongs to you. JClaw has a single **admin** operator, so the [Subagents](/subagents) page shows and controls every run on the instance. The same is true of `/subagent info`, `log`, and `kill`. `/subagent list` stays scoped to the current conversation, and `history` stays scoped to runs the current agent spawned.
:::

## Where coding output lands

Every `runtime=acp` coding run but one that [edits JClaw](/guide#subagents-edit-jclaw) works inside its own folder. JClaw picks the folder in this order:

1. **The folder you name.** Name it in chat. For example, say "continue in create-fibonacci-program". The agent passes the name as the `folder` argument of `subagent_spawn`. An existing folder is reused, so a run can continue an earlier one. A new name creates that folder. `folder` is one folder name of at most 100 characters, never a path.
2. **A new folder named from the task.** The task "create fibonacci program" runs in `create-fibonacci-program/`. A repeated task never reuses an earlier run's folder. Collisions get `-2`, `-3`, and so on as suffixes.

Both sit under one parent folder. By default, the parent is in the child agent's workspace: `workspace/<agent>/coding/`. Because the files live in the workspace, the agent's filesystem and documents tools can read them directly in later turns. Setting `subagent.acp.workdir` (the **acp.workdir** field in Settings → **Coding**) moves the parent to the folder you name: `<workdir>/<folder>/`. The agent's tools can then read the output only if that folder is inside its workspace.

JClaw records the folder on the run. When you named the folder, it is the first line of the [log](/guide#subagents-coding-run-log): `new folder PATH` or `continuing in PATH`. If JClaw then refuses to start the run, that line stays, although the new folder is gone. A **Tool** line shows the full path of the file it touched.

Two rules protect your files:

- **JClaw never falls back to another folder.** If it cannot create the run's folder, the run fails and says why. A typo in **acp.workdir** or a drive that is not connected causes this. So does a folder JClaw may not read: the parent folder, the run's own, or one above them that your account owns or can write in. The error names the folder.
- **JClaw never deletes a coding folder a run worked in.** Deleting a run, a chat, or a task removes the run's record and log. The folder and the files in it stay until you remove them. JClaw removes only an empty folder that it made for a run it then refused to start.

:::tip Running JClaw from a source checkout
The default parent, `workspace/<agent>/coding/`, is inside the folder JClaw runs from. If that folder is a Git checkout, a harness that looks upward for a repository finds JClaw's own, with its instruction files. Set **acp.workdir** to a folder outside the checkout, for example `~/coding-runs`, so that each run starts in a clean folder. With **acp.sandbox** on, a folder inside JClaw's own works only if it is in the agents' workspaces folder.
:::

## Sandboxing coding runs (opt-in)

By default, a coding harness runs behind a fence. It can read and write everything your account can, except JClaw's own `data`, `certs` and `logs` folders, its backup folder, the folder where skill updates keep your files, and the workspace's `.skill-staging` and `.mcp-runner-files` folders: it can neither read nor write those. So a run you ask to work on JClaw itself can do it the way a developer does: make a worktree under `.claude/worktrees/`, build, test and commit. As with the Main Agent's commands, it cannot attach to JClaw's own Java process, and on macOS it cannot have the system open an app, or rename, move, delete or mount a disk image over the agents' workspaces folder or a folder that holds JClaw. On Linux your kernel can also keep it from stopping a program it did not start: see [Limits that depend on your Linux kernel](/guide#settings-linux-kernel-limits). Nor can it change the program files of an MCP server you set to run without the fence, read JClaw's own folders or open apps. Its `coding/<slug>/` working directory organizes its output but confines nothing. Where the fence cannot start, such as on native Windows, every coding run is refused.

Two more limits hold for a coding run behind the fence on Linux. It cannot rename, move or delete the agents' workspaces folder, JClaw's own folder or a folder that holds JClaw. And a harness cannot start a sandbox that mounts folders of its own. Codex does that for each command it runs, so with `codex exec` its commands fail with "No permissions to create a new namespace". Set `subagent.acp.command` to `codex exec -s danger-full-access` there: Codex then adds no sandbox of its own, and JClaw's fence is the only limit on the run.

For a stricter boundary, set `subagent.acp.sandbox` with the **acp.sandbox** control in [Settings → Coding](/guide#settings-coding). It takes three values: `false` (the default; the fence above), `true` (confine every run), or `untrusted` (confine only runs whose origin channel is not your own web chat or voice mode, which means an inbound channel, the prompt-injection surface; your own runs from web chat and voice mode stay behind the fence). A confined run cannot work on JClaw's own code, since it reaches neither JClaw's `.git` nor its `.claude` folder:

* **macOS** wraps the harness in `sandbox-exec`. Writes are confined to the session directory, the system temp directories, `/dev`, and the harness's declared state paths (its own config, for example `~/.claude`). Reads of `~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.config/gcloud`, `~/.kube`, and `~/.netrc` are denied. JClaw's own `data`, `certs`, `conf` and `logs` folders, its backup folder, the folder where skill updates keep your files (`data/skill-kept` unless `jclaw.skills.keptPath` moves it, and hidden wherever it is), and the workspace's `.skill-staging` and `.mcp-runner-files` folders can be neither read nor written, and neither can JClaw's own `.git` and `.claude` folders. The run cannot rename, move or delete a folder that holds one of these, or mount a disk image over any folder. Everything else stays readable.
* **Linux** wraps it in `bwrap`. The visible filesystem is built from nothing, so secrets are absent rather than merely denied. Only the session directory is writable, and only the harness's declared state paths (its own config, for example `~/.claude`) are bound back. JClaw's own folders are hidden too, its `.git` and `.claude` among them, even when JClaw is installed outside your home folder.
* **Windows** is supported through **WSL2** (it uses the Linux path). Native Windows and WSL1 have no sandbox.

A confined run is refused when its own folder is, lies in or holds `~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.config/gcloud`, `~/.kube` or `~/.netrc`, whether or not you have one. So it cannot work in your home folder itself, in `~/.config` or in a folder above them. The error names the folder and what it holds. Give the run a folder of its own instead, such as a project folder. Your home folder can still be **acp.workdir**, since each run then gets its own folder below it.

A confined run is also refused when its own folder is or holds a folder JClaw runs from or keeps its own files in: JClaw's own folder, the Play framework, the Java that JClaw runs on, `~/.gradle`, or a folder the run may not read, such as your backup folder. If you reach one of these through a link, a folder that holds the link, or that the link goes into and out of again with `..`, counts as well. If you keep JClaw beside your projects, set **acp.workdir** to the folder that holds them all and name the project's folder, and the run works there.

The same goes for a folder inside one that JClaw runs from, such as `app` or `bin` in JClaw's own folder, or a new folder beside them, because JClaw runs what is in there without a sandbox. The agents' workspaces folder is the exception, so a run in its default folder still works. The error names the folder. If **acp.workdir** points into JClaw's own folder, set it to a folder somewhere else, for example `~/coding-runs`, or clear it so that each agent uses its own workspace. To have a run change JClaw itself, ask for a [coding run that edits JClaw's own files](/guide#subagents-edit-jclaw).

A confined run also cannot attach to JClaw's own Java process, or to any other Java program of yours, such as an IDE, a Gradle daemon or another JClaw, for example with `jcmd`, or send a signal to a program outside the run. On macOS it also cannot have the system open an app with `open`, so the harness cannot open your browser, for example to sign in or to show you a link. The run can still attach to a Java program it starts itself, such as a test run or a Gradle build, except when JClaw runs in Docker: there Docker hides parts of `/proc`, so `jcmd`, `ps` and `pgrep` do not find the programs the run started. On macOS, `jps` and `jcmd -l` run outside the run do not list the Java programs it starts. It cannot reach a program outside the sandbox through a socket file, such as Docker or your SSH agent, unless the harness declares that socket. No harness declares one today. Two kinds of socket file stay open on macOS: the one the system uses to look up network names, and the one a Java program the run started listens on for `jcmd`. On macOS the run also cannot remove or rename a socket file, even one it made, or connect to one it made, so a tool that talks to its own helper program through a socket file fails. On Linux the run gets empty `/run` and `/var/run` folders of its own, so the Docker and Podman sockets are not there, but a socket file in another folder can still be reached.

The sandbox **fails closed**. If it is enabled where no mechanism is available (native Windows, WSL1, or a WSL2 kernel with unprivileged user namespaces disabled), the run is aborted with an actionable error rather than launched unsandboxed. In `json` and `rpc` modes, and with a harness driven over native ACP, a run is also refused when one of the harness's declared state paths, such as `~/.claude`, is a link into a folder the run may not read. The error names the path and the folder: replace the link with a real file or folder. `batch` mode opens no state path, so such a link does not stop a run there. In every mode, a run is refused when its own folder, or a folder above it, is a link into a folder the run may not read, such as JClaw's `data` folder. The same goes for a link to a folder JClaw runs from, or to one that holds it: JClaw's own folder, the Play framework, the Java that JClaw runs on and `~/.gradle`. A run is also refused when a link leads its folder into another agent's workspace, or to a folder that holds one, for the Main Agent's runs as for any other agent's. Where the other agent's workspace is itself a link, this covers the place it leads to, even one that is not made yet, and a folder that holds another link on the way there. The same goes when a link makes the run's own folder the workspaces folder, a folder that holds it, the agent's own workspace as a whole, or any other folder directly in the workspaces folder, which a new agent of that name would take over. A `coding` folder that links to an ordinary folder inside the workspaces folder still works, since each run's own folder lies one level deeper there. A run's default folder, and a link within the agent's own workspace, still work, with one exception: a link may not lead a custom agent's run to one of the agent's copies of the built-in skills, to a folder that holds one, or to the name of a built-in skill the agent has no copy of. Where such a copy is itself a link, that goes for the folder it leads to. These rules about workspaces and built-in skills apply only where a link leads the run there. To have a run work in another agent's workspace, set **acp.workdir** to that folder's real path, with no link in it. That setting applies to every agent's runs, so while it names a workspace, all of them work there. The error names the run's folder and where it leads: replace the link with a real folder. A link JClaw cannot follow is refused too. A refused run leaves no new folder behind. A run that starts can change what its own folder holds, but cannot rename, move or delete that folder itself. The **acp.sandbox** control says when this host lacks `sandbox-exec` or `bwrap`. It cannot detect a `bwrap` whose namespaces are disabled, or one that starts but cannot give the run a process list of its own: there every confined run is aborted while the control shows no problem. Network egress stays open; the harness needs its API. Off by default.

## Where to go next

Subagents fan out work *now*, in this turn. Two sections ahead cover fanning out *later*:

- [Tasks](/guide#tasks): scheduled work the agent figures out at fire time.
- [Reminders](/guide#reminders): scheduled pre-written nudges that skip the LLM entirely.
- [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders): side-by-side comparison.