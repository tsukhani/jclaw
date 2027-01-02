# Subagents

A subagent is a helper that your agent starts for one piece of work. It works in its own conversation and reports back. Ask for one when a job is long, or when several jobs can run at the same time.

## Ask for a subagent {#ask}

Ask in [Chat](/chat), in your own words:

> "Spawn a subagent to research standing desks under $500, then summarize."

Your agent picks the settings. By default it waits for the subagent and then carries on with the reply. While the subagent works, it has a row in the chat's **Running work** section, which says **Chat is waiting**.

A subagent is a copy of the agent that starts it, with the same limits. It makes its own model calls, so it costs tokens like any other turn.

## Choose how it runs {#modes}

| Say | Mode | What happens |
|---|---|---|
| "Do this for me" | `session` (default) | Your agent waits. The work is in a conversation of its own. |
| "Show me the work here" | `inline` | Your agent waits. The work is in this chat, in a block you can open. |
| "Do this in the background" | `async` | You keep talking. The result comes as a card in the chat. |

On Telegram, Slack and WhatsApp, a background result also arrives as a message.

Background work needs a chat that only you read. In a group, or in someone else's chat, your agent waits for the subagent instead.

### Let a background result start a turn {#background-results}

Your agent can read a background result later. It acts on the result by itself only if it was waiting for it.

To make every background result start a turn, switch on **wakeOnCompletion** in Settings › **Subagents**. It is off by default, and each extra turn costs tokens.

## Choose what it knows {#context}

| Choice | What the subagent knows | Extra cost |
|---|---|---|
| `fresh` (default) | Only the task it was given | None |
| `inherit` | The task and a summary of your recent chat. It also gets your agent's tools. | One model call |

With `fresh`, put everything the subagent needs in your request. For the other choice, say that it should continue from this chat.

## Choose a model {#model}

A subagent uses the same model as your agent. The Main Agent can use another one when you ask:

> "Spawn a subagent on `ollama-cloud` with model `qwen3-coder` to refactor this function."

Other agents cannot choose. Their subagents run on the agent's own model.

To use one model for all subagents, set **model** in Settings › **Subagents**. It does not change agents that are [handed work](/guide#subagents-agent-spawn).

## Give it a picture or a recording {#files}

A subagent does not see the files in your chat. Ask your agent to pass them on:

> "Spawn a subagent to check the screenshot I just sent against our style guide."

- Your agent can pass on pictures, audio and video, from this chat or from its workspace.
- The limits on size and number are the same as for [chat attachments](/guide#chat-attachments).
- Inline subagents and [coding runs](/guide#coding-runs) take no files.
- Only your own messages can pass on files. A request from someone else is refused.

If one file cannot be passed on, no subagent starts, and your agent learns why.

## Run several at once {#several}

> "Spawn three subagents, one for each laptop, and give me one table."

Your agent starts them together and collects all the replies. By default, five can run at the same time for one agent.

If you stop your agent while it collects them, the subagents keep working. Ask it later to collect the results.

## Use subagents in a task {#in-tasks}

A [task](/guide#tasks) can start subagents too, if its instructions say so. They differ from subagents in a chat:

- **Where you find them.** No chat shows them. Open the task's run on the [Tasks](/tasks) page, or look on the [Subagents](/subagents) page.
- **When they are deleted.** They go when their task run goes. A task keeps its ten newest runs. To keep a result, have the task save it to a file or send it to you.
- **What they may do.** They get no more trust than the task has. If the task has a list of tools, the list limits them too.
- **What they know.** They get no summary of a chat, because a task has none.

:::gotcha A tool list does not limit a coding run
A [coding run](/guide#coding-runs) is a separate program with its own tools. To stop a task from starting one, leave `subagent_spawn` out of its tool list.
:::

## Hand work to another agent {#agent-spawn}

With `agent_spawn`, an agent gives a task to another of your agents. That agent uses its own tools, model and instructions, so it can do things that the first one cannot.

> "Ask the legal agent to check this contract."

The Main Agent can do this by default. For any other agent, switch on `agent_spawn` under **Tools** on its [Agents](/agents) page.

- An agent can hand work to any enabled agent you made, except itself. No agent can hand work to the Main Agent.
- The other agent sees only the task, not your chat.
- The first agent waits for the reply. JClaw treats the reply as outside content, like a web page.
- Files that the other agent saves stay in its own workspace. The first agent can link to them.
- It works only in a chat that you alone read, or in a task that you set up there or trusted.
- A subagent cannot hand work on.

## Change the limits {#limits}

These are in Settings › **Subagents**:

| Setting | Default | What it limits |
|---|---|---|
| **maxDepth** | 1 | Levels of subagents. With 1, a subagent cannot start its own. |
| **maxChildrenPerParent** | 5 | Subagents and handed-over work that one agent can have running. |
| **maxHandOffs** | 10 | Times that work can be handed over in one turn, all agents together. |
| **defaultRunTimeoutSeconds** | 300 | Seconds without activity before JClaw stops a subagent. |
| **defaultYieldTimeoutSeconds** | 300 | Seconds an agent waits for one background subagent. 0 means until it ends. |

No subagent runs longer than 30 minutes, however busy. This covers coding runs too. To change it, set `subagent.maxWallClockSeconds`, where 0 means no limit. It is one of the [settings with no control](/guide#settings-security-source-only-controls).

### When something goes wrong {#problems}

| Message | What to do |
|---|---|
| "depth limit 1 exceeded" | A subagent tried to start its own. Raise **maxDepth** if you want that. |
| "breadth limit 5 exceeded" | Too many are running. Wait, or raise **maxChildrenPerParent**. |
| "hand-off limit 10 reached" | Raise **maxHandOffs**, or ask for less in one turn. |
| "only the main agent picks a subagent's model" | Ask the Main Agent, or change the agent's own model. |
| "Reply was truncated by the model" | The reply is cut short. Split the work, or use a model with a larger context window. |

## Watch or stop a subagent {#watch-and-stop}

| Where | What you can do |
|---|---|
| **Running work**, in the chat | Follow this chat's subagents, open one with **Open full run**, or press **Stop**. |
| The [Subagents](/subagents) page | See every run of every agent. Use **View transcript**, **Quick preview** or **Kill run**. |
| `/subagent`, in a chat | List, read or stop runs by typing. |

If you stop your agent while it waits for one subagent, that subagent stops too.

| Status | Meaning |
|---|---|
| `RUNNING` | It is working. |
| `COMPLETED` | It finished and gave its reply. If its model could not answer, the reply is an error message. |
| `FAILED` | An error stopped it before it could reply, such as a coding run that failed or a restart of JClaw. |
| `KILLED` | You stopped it, or stopped the agent that was waiting for it. |
| `TIMEOUT` | It did nothing for too long, or reached the total time limit. |

### Type a command {#commands}

| Command | What it does |
|---|---|
| `/subagent list` | Lists the runs of this chat, with their numbers. |
| `/subagent info <id>` | Shows one run's status, times and result. |
| `/subagent log <id>` | Shows the main events of a run. |
| `/subagent history <id>` | Shows the first 20 messages of a run that this chat's agent started. |
| `/subagent kill <id>` | Stops a run. |

On Telegram, Slack and WhatsApp, only you can use these. Anyone JClaw cannot identify as you gets **Only the operator can use this command.**

## Delete old runs {#delete}

On the [Subagents](/subagents) page, select runs and press **Delete N**, or press **Delete all**. With a filter on, the button reads **Delete all matching**.

This deletes the record, the transcript and the temporary copy of the agent. It cannot be undone. Runs that are still working are skipped.

Three things always stay: your own agents, the chat that an inline subagent wrote in, and the folder of a coding run.

## Where to go next

- [Coding Runs](/guide#coding-runs): use Claude Code, Codex or another coding agent.
- [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders): pick the right one.
- [Tasks](/guide#tasks): run work on a schedule.
