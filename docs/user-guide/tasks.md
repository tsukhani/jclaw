# Tasks

[Subagents](/guide#subagents) fan work out *now*. **Tasks** fan work out *later*. A task is a unit of background work. The agent runs it on a schedule, outside the flow of a live conversation. Tasks come in four flavors:

- **Immediate**: runs as soon as it is created.
- **Scheduled**: runs once, at a specific date and time.
- **Interval**: runs every N minutes, hours, or days. It has no calendar awareness.
- **Cron**: runs on a Spring 6-field cron schedule, or on one of the shortcuts `@hourly`, `@daily`, `@weekly`, `@monthly`, or `@yearly`.

The [Tasks](/tasks) page is where you observe and manage every task across all your agents. For schedule-and-nudge work that does not need an agent turn, such as "remind me in 30 minutes to take the laundry out", use [Reminders](/guide#reminders) instead. If you are choosing between tasks, reminders, and subagents, the [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders) section lays out the three side by side.

## How tasks get created

You do not create tasks from the [Tasks](/tasks) page directly. The page is a viewer, not an editor. **Agents** create tasks through the built-in `task_manager` tool. The natural way is to ask an agent in [Chat](/chat):

> "Every weekday at 9am, summarize my unread Slack DMs and send me the summary on Telegram."

The agent calls `task_manager` with a `createTask` action, translates your phrasing into a schedule string, and your task appears on [Tasks](/tasks) within seconds.

The main agent follows the built-in **task-creator** skill when it creates or changes a task. The skill has it:

- write steps that name each tool and action exactly, with its arguments
- give the task only the tools those steps need, and say what the task must never do
- stop and report when a step fails, instead of trying another way
- run the task once to check it, asking you first if that run would email or message anyone else, or change something other people use

JClaw installs the skill on the main agent every time it starts. Another agent gets it when you install it on that agent from the [Skills](/skills) page.

### The unified schedule string

There is one creation action, `createTask`. It takes a single `schedule` parameter, and the agent picks one of four shapes:

| Shorthand                                       | Type      | Meaning                                                |
|-------------------------------------------------|-----------|--------------------------------------------------------|
| `now`                                           | IMMEDIATE | Run as soon as the row is saved.                       |
| `30m` / `2h` / `1d`                             | SCHEDULED | Run once at *now + duration*.                          |
| `2026-06-13T15:00` (ISO date-time)              | SCHEDULED | Run **once** at a specific calendar moment, in the task's timezone (an explicit offset like `+08:00` is honored as-is). |
| `every 30m` / `every 2h` / `every 1d`           | INTERVAL  | Recur every N (minimum 1 minute via shorthand).        |
| Spring 6-field cron (`0 0 9 * * *`) or `@daily` | CRON      | Calendar-aligned recurrence.                           |

The **Schedule** column shows the schedule in plain words. For example, `every 30m` shows as "every 30 min", and `0 0 9 * * *` shows as "daily at 9 AM".

For something that should happen **once** on a given day, use the absolute date-time, **not** a cron. The date-time produces a one-shot `SCHEDULED` task. It shows `PENDING`, fires once, then shows `COMPLETED`. A cron with a fixed month and day (e.g. `0 0 15 13 6 *`) would silently repeat *every year* and show as recurring (`ACTIVE`).

### What `task_manager` exposes

| Action                | What it does                                                                                                |
|-----------------------|-------------------------------------------------------------------------------------------------------------|
| `createTask`          | Create a task with any of the schedule shapes above.                                                        |
| `updateTask`          | Partial update by name. Fields you do not provide stay as-is.                                               |
| `pause`               | Stop a task from firing while keeping its schedule. Resume later without re-typing it.                      |
| `resume`              | Re-enable a paused task, re-arming a one-off fire that lapsed during the pause.                              |
| `runNow`              | Fire a task immediately by name. A recurring task keeps its schedule. Revives `CANCELLED` and `LOST` rows on the way through. Run from a chat, it tells that chat how the run ended (see below). |
| `cancelTask`          | Set status to `CANCELLED`, which stops fires but keeps the row so `runNow` can revive it later. |
| `deleteTask`          | Permanently delete the task and its run history. Irreversible.                                              |
| `listRecurringTasks`  | List every recurring task currently configured for this agent.                                              |
| `listReminders`       | List every reminder (`payloadType="reminder"`) currently scheduled for this agent.                          |

`createTask` and `updateTask` also take `enabledToolNames`, a JSON array of the tools a fire may use. The agent's other tools are withheld from that task, and leaving it unset gives the task all of them. An [MCP server](/guide#skills-tools-mcp) is one name on the list, such as `mcp_google-workspace`, which gives the task all of the server's actions. To give it only some of them, list each one as the server's name, a `/` and the action, such as `mcp_google-workspace/search_gmail_messages`. The fire then sees and can run only those actions. A call to any other action of that server is refused before it reaches the server. If the server stops offering an action the list names, for example after an update renames it, each run warns on the [Logs](/logs) page, and the task's **Tools** pill for that action turns amber. A subagent the task starts gets the same list. To give a tool to the subagents only, write `subagents:` before its name, such as `subagents:exec`. The task's own run is then not offered it, and every subagent it starts is. Its pill says *subagents only*. The fire is also told only about the tools on its list, so it does not try the others. A subagent that a fire starts is held to the same list, and so is any subagent that one starts, and any agent a fire hands work to with `agent_spawn`. A [coding harness](/guide#subagents-acp-harness) is an external program with its own tools, so the list does not bind it. Leave `subagent_spawn` out of the list if the task must not start one, and `agent_spawn` if it must not hand work to another agent. They also take `modelProvider` and `modelId`, which pin the task to that model (see **Model** under *Editing a task's instructions*). Set both, because a pin with only one is ignored.

For the agent to be able to use any of these actions, **Tools → task_manager** must be switched on for that agent on the [Agents](/agents) page.

### Running a task from chat

When an agent runs a task from a chat, with `runNow` or through its `jclaw_api` tool, JClaw tells that chat how the run ended. The agent does not wait or keep checking. When the run is over, a short notice appears in the chat. It says whether the run completed or failed, how long it took, and where its output went. Then the agent tells you.

The output itself goes only where the task's delivery sends it, never into the chat that started the run. A task with no delivery keeps its output on the Tasks page; select **Open tasks** on the notice to go there. The notice asks the agent not to fetch or repeat the output in the chat. That is a request to the agent, not a block.

An error message can hold private details, so the notice shows one only in a chat that just you read, with any key in it hidden. In a group chat, the notice says the reason is on the Tasks page. Only the agent that owns the task, or `main`, is told how its run ended. If two chats ask about the same run, the first one to ask is told.

A paused task does not run, so the agent is told that straight away instead of waiting. If you cancel the run, or JClaw stops it for running too long, the notice says it was cancelled. If a restart cuts a run short, the notice says so once JClaw is back. If a run fails and will be retried, the notice comes when the task's next run ends.

### Cancel vs delete

Two ways to stop a task. They are not the same:

- **Cancel** keeps the row around. The task stops firing, but you can revive it later with `runNow` (it pops back to `PENDING` or `ACTIVE`) or by editing the schedule. Use this when you might want it back.
- **Delete** is permanent. It removes the `Task` row and every `TaskRun` underneath it. The subagent and coding runs that those fires started go with it. If the task is running when it is deleted, that run stops at its next step. Deleting an agent deletes its tasks, and its subagents' tasks, and stops their runs the same way. A run that deletes its own task with `deleteTask` goes on to the end, unless its agent is deleted too. Use this when you are done with it for good.

## The Tasks page

The [Tasks](/tasks) page shows every task. It has two view modes, Table and Calendar. You switch between them with the two icons next to the **Tasks** title. Calendar persists in the URL (`?view=calendar`), so refresh and shareable links survive. Table is the default and writes nothing.

### Dashboard stats

A KPI strip above the list shows eight tiles: **Runs today**, **Success rate**, **Avg duration**, and the live **Running / Paused / Active / Pending / Failed** task counts. **Paused** counts schedules you have suspended. They are excluded from **Active** and **Pending**, so a paused task is counted once, not twice. The first three are derived from your task **run history**. To clear them, click the **Reset stats** control (the circular-arrow icon at the right of the page header): it deletes completed/failed/cancelled run history, so the run-derived KPIs reset. It keeps in-flight runs. The live task-status counts are unaffected, because they reflect current task state, not history.

### Filters

The top of the page is a filter bar. It accepts free-text keywords and typed keys:

| Key       | Example              | Matches                                                                          |
|-----------|----------------------|----------------------------------------------------------------------------------|
| `q:`      | `q:summary`          | Lucene full-text on task name + description.                                     |
| `status:` | `status:PENDING`     | One of `PENDING`, `ACTIVE`, `RUNNING`, `LOST`, `COMPLETED`, `FAILED`, `CANCELLED`, or `PAUSED`, which matches suspended live schedules. |
| `type:`   | `type:CRON`          | `IMMEDIATE`, `SCHEDULED`, `INTERVAL`, or `CRON`.                                 |
| `agent:`  | `agent:morning-bot`  | Tasks owned by the agent with this name, in any case. A name no agent has lists no tasks. |
| `transcript:` | `transcript:"daily briefing"` | Full-text search over the transcripts of past fires. Hits are listed in a panel below the bar rather than filtering the table, each with a short excerpt around the match; click one to open that run's full trace. A hit has every word you type, and a word matches the start of a longer one (`invoi` finds `invoice`). Put quotes around a search of more than one word. They keep the words together in the bar, but the words can be in any order. `AND`, `OR` and `NOT` are searched as ordinary words. |

Tokens combine. `q:summary status:PENDING type:CRON` shows pending cron tasks containing "summary."

A note under the search box says when results can be missing, because JClaw is rebuilding its [search index](/guide#conversations-and-channels-filtering-and-search) or could not.

### Columns (Table view)

| Column        | Meaning                                                                                                 |
|---------------|---------------------------------------------------------------------------------------------------------|
| **Name**      | Short identifier the agent gave the task.                                                               |
| **Type**      | `IMMEDIATE`, `SCHEDULED`, `INTERVAL`, or `CRON`.                                                        |
| **Schedule**  | The schedule in plain words, such as "every 30 min" or "daily at 9 AM".                                 |
| **Status**    | Color-coded; see *Status states* below.                                                                 |
| **Agent**     | Which agent owns the task.                                                                              |
| **Channel**   | Where the task's output is delivered (e.g. a Telegram/Slack target, or `none`), shown as a humanized name. Editable inline when the row is expanded. A web conversation that you save here, or that the Main Agent saves, receives the output, whichever agent owns the task. A web conversation that the task's own agent saved receives it only when the conversation is that agent's own or one that started a run of it. Otherwise the run is marked `NOT_DELIVERED` and nothing is written into the conversation. When the agent later changes its task's delivery, instructions, name, schedule, timezone or tools, the target follows the agent's rule again, so the agent cannot rewrite a task and have new text delivered into a conversation you chose for the old one. Pausing and resuming the task does not change this. A target saved before JClaw recorded who saved it counts as the agent's. Save it here again to make it yours. |
| **Next Run**  | When the task will fire next, formatted in the task's effective timezone (see *Timezones*).             |
| **Retries**   | Current attempts / max attempts. Failed fires are retried up to this cap before marking `FAILED`; a recurring task gets a fresh budget for each occurrence. |
| **Actions**   | Per-row controls (see *Per-row actions*).                                                               |

### Status states

| Status      | Meaning                                                                                                       |
|-------------|---------------------------------------------------------------------------------------------------------------|
| `PENDING`   | One-shot (`IMMEDIATE` / `SCHEDULED`) waiting to fire.                                                          |
| `ACTIVE`    | Recurring (`CRON` / `INTERVAL`) in steady state, waiting for its next cadence.                                |
| `RUNNING`   | Mid-fire right now.                                                                                            |
| `LOST`      | Was `RUNNING` when its heartbeat went stale, usually because JClaw stopped mid-run. The run is not started again: a one-off ends `FAILED` and a recurring task waits for its next time. |
| `COMPLETED` | Terminal for one-shot tasks. Recurring tasks never reach `COMPLETED` unless explicitly cancelled.              |
| `FAILED`    | A one-shot that hit the retry cap or a non-recoverable error, or whose run a restart cut off. Click **Retry** to requeue. A recurring task does not end here: a failed occurrence waits for the next one, unless its schedule has no next fire (a malformed cron, say). |
| `CANCELLED` | `cancelTask` was called. Row is preserved; `runNow` revives it.                                                |
| `PAUSED`    | Shown in place of `PENDING` or `ACTIVE` while the schedule is suspended, by you or by JClaw after failed runs (the reason then shows under the task's name). Display-only. Pause sets a flag and keeps the underlying state, which is why **Resume** picks a recurring cadence straight back up. A one-off whose moment passes while paused has its fire dropped; resuming re-arms it (immediately, if that moment is now in the past). |

### Lifecycle

These states are not independent. A task moves between them on a fixed set of transitions. One-shot tasks (`IMMEDIATE` / `SCHEDULED`) begin at `PENDING`. Recurring tasks (`CRON` / `INTERVAL`) begin at `ACTIVE`. Both flip to `RUNNING` for the duration of each fire, and back out when it ends:

```text
one-shot     PENDING ──▶ RUNNING ──▶ COMPLETED        (done — a fired one-shot is terminal)
recurring    ACTIVE  ──▶ RUNNING ──▶ ACTIVE           (loops once per cadence)

failure      RUNNING ──▶ PENDING/ACTIVE               (transient: retry on backoff)
             RUNNING ──▶ FAILED ──▶ (Retry) ──▶ PENDING  (one-shot: permanent / retries used up)
             RUNNING ──▶ ACTIVE                       (recurring: permanent / retries used up — next occurrence)

restart      RUNNING ──▶ FAILED ──▶ (Retry) ──▶ PENDING  (one-shot: the cut-off run is not started again)
             RUNNING ──▶ ACTIVE                       (recurring: next occurrence)

operator     PENDING/ACTIVE ──▶ CANCELLED ──▶ (runNow / re-enable) ──▶ PENDING/ACTIVE
```

The transitions, one by one:

- **Fire starts.** At the scheduled moment the task flips to `RUNNING` and a fresh run opens. You will see the blue `RUNNING` pill and a live elapsed-time counter in the run history.
- **Success.** A one-shot ends `COMPLETED`; it has served its purpose. A recurring task drops back to `ACTIVE` to await its next cadence. If the task has a delivery target, the reply is pushed afterward.
- **Transient failure.** A recoverable error (network blip, rate-limit, a provider its circuit breaker has paused) that comes before any tool has run in the fire bumps the **Retries** counter and reschedules on a backoff: `30s → 60s → 5m → 15m → 1h`. If every provider the fire tried was paused by its circuit breaker, the retry waits for the backoff or until one of those breakers lets calls through again, whichever is later. It still counts as a retry. The task returns to its waiting state between attempts, then re-enters `RUNNING` on the retry.
- **Permanent failure.** A non-recoverable error, any error after a tool has run in the fire (its message ends "(not retried: a tool already ran in this fire)"), or a reached retry cap, ends a one-shot task `FAILED`; **Retry** requeues it. A recurring task ends only that occurrence: the run is recorded as failed, the error shows on the task, and it returns to `ACTIVE` for its next occurrence with a full retry budget. With [Alerts](/guide#settings-alerts) on, JClaw sends you a message when this happens. If you set `pauseAfterFailedOccurrences` at **Settings → Tasks**, a recurring task whose scheduled runs fail that many times in a row is paused instead. You get one alert that says so, and the task stays paused until you resume it. A run that completes starts the count again.
- **Restart or crash.** If JClaw stops while a task is running, for a restart, an upgrade or a crash, that run is not started again, so nothing it already did, such as a message it sent, happens twice. When JClaw is back, the chat waiting on the run and your [alerts](/guide#settings-alerts) say so. A one-off task ends `FAILED` with the reason; click **Retry** to run it again. A recurring task waits for its next time, which the alert names, unless you click **Run once**. After a crash that run can take about three minutes to start, because JClaw first makes sure that the old one is dead. Until JClaw notices, the task may show `RUNNING`, or `LOST` after about a minute.
- **Time limits.** Two limits are set at **Settings → Tasks**. A fire that does nothing for `fireIdleSeconds` seconds (default `600`, ten minutes) is cancelled. Work done by any subagent it started that is still running counts, and so does a shell command that is still running. So a busy fire keeps going. No fire runs longer than `fireMaxDurationSeconds` seconds (default `1800`, 30 minutes), however busy. `0` turns either limit off.
- **What a cancel stops.** Cancelling a fire, by hand or through a limit, also stops the subagents it started. The tool the fire is running stops too (a running shell command is ended). Then the fire stops at its next safe point, the top of a model round or between tool calls.
- **Operator stop.** *Cancel* moves a task to `CANCELLED` (the row is kept; `runNow` or **Re-enable** revives it). Cancelling a single in-flight **run** stops only that fire and returns the task to its waiting state. The recurring schedule is left intact.

:::note Reminders ride the same machine
[Reminders](/guide#reminders) move through these exact states. Only the *body* of a fire differs: a verbatim nudge instead of an agent turn. So a one-off reminder goes `PENDING → RUNNING → COMPLETED` (and removes itself right after if auto-delete is on), while a recurring reminder cycles `ACTIVE → RUNNING → ACTIVE` like any recurring task.
:::

### Per-row actions

| Icon             | Appears when                                              | Effect                                                                                |
|------------------|-----------------------------------------------------------|---------------------------------------------------------------------------------------|
| ▶ Run once       | Recurring and live (`PENDING` or `ACTIVE`), no fire in flight | Fires immediately. A cron task's next scheduled run is unchanged; an interval starts again from this run. If the last fire is still sending its output, the new one starts as soon as it finishes. Greyed out while paused. A paused task's fire body is skipped, so running it would do nothing. |
| ⏹ Cancel running fire | Recurring with a fire in flight                      | Stops that fire at the next safe point; the schedule is untouched.                    |
| ⏸ Pause          | Any live task (`PENDING` or `ACTIVE`), recurring or one-off   | A toggle, not a one-way action: click to suspend the schedule, click again to resume. It stays a pause icon and lights amber while engaged, and the row's status reads `PAUSED`. On a one-off it is the reversible alternative to **Cancel**. |
| 🚫 Cancel        | One-off with status `PENDING`                             | Stops it firing. The row is kept; **Re-enable** or `runNow` revives it.               |
| ↺ Re-enable      | Status is `CANCELLED`                                     | Re-arms a one-off's fire, or resumes a recurring task at its next scheduled fire.     |
| ↻ Retry          | Status is `FAILED` or `LOST`                              | Runs it again at once. A recurring task keeps its schedule.                           |
| 🗑 Delete        | Always                                                    | Hard-delete the task and its run history. Confirms first.                              |

For bulk delete, click the trash icon in the page header to enter multi-select mode, tick rows, then click **Delete N**.

To keep an audit copy, click **Export** in the filter bar. It downloads a JSON bundle (`jclaw-tasks-audit-<timestamp>.json`) of the tasks currently listed, each with its run history. An open run trace has its own **Export JSON** button for that one run.

### Calendar view

**Calendar** view projects every `CRON` and `INTERVAL` fire in the visible range, and pins `SCHEDULED` and `IMMEDIATE` tasks to their next run, on a month, week, or day grid. It is handy for spotting double-bookings before a task fires.

## Cron syntax

JClaw uses **Spring 6-field cron**, where the first field is seconds:

```text
second  minute  hour  day-of-month  month  day-of-week
```

A few examples:

| Expression       | Meaning                            |
|------------------|------------------------------------|
| `0 0 9 * * 1-5`  | 9:00 every weekday morning.         |
| `0 */15 * * * *` | Every 15 minutes, around the clock. |
| `0/30 * * * * *` | Every 30 seconds.                   |
| `0 0 0 1 * *`    | Midnight on the 1st of every month. |
| `0 30 18 * * 5`  | 6:30 PM every Friday.               |
| `@daily`         | Midnight every day.                 |
| `@hourly`        | Top of every hour.                  |

When in doubt, ask the agent. `task_manager` knows Spring cron and can translate a plain-English schedule into a valid expression for you.

## Timezones

`CRON` and `SCHEDULED` tasks need a wall-clock interpretation. The effective zone resolves through this chain:

1. Per-task `timezone`, set on this page, by the agent, or through the API. It takes an IANA name, such as `Asia/Kuala_Lumpur` or `America/New_York`. JClaw refuses an offset such as `UTC+8` or `+08:00`, which follows no daylight saving.
2. Operator default at **Settings → Tasks → defaultTimezone**.
3. The `tasks.defaultTimezone` line in `application.conf` (shipped commented-out; uncomment to pin a zone).
4. The app timezone at **Settings → Timezone** (`app.timezone`), which itself defaults to the server's JVM zone.

`INTERVAL` and `IMMEDIATE` tasks ignore timezone. Their schedule is duration-based, not wall-clock.

## Retention

Completed, failed, cancelled, and lost tasks are kept for **N days**, then swept by a daily cleanup job. The retention TTL is configured at **Settings → Tasks → retentionDays** and shown in the middle of the page header (for example, "Retention: 30 days"), so auto-deletes do not surprise you. Setting retention to `0` disables the sweep.

Independently of that day-based TTL, JClaw keeps only the **10 most recent runs per task**. Each new fire prunes older run history for that task. A frequently recurring task (an every-30-minutes labeler, say) therefore never grows its run table without bound: you always have the latest ten fires, while the day-based sweep removes whole terminal (completed/failed/cancelled/lost) tasks past the TTL.

A run that is pruned or swept takes the subagent and coding runs it started with it: their records, their logs, and the temporary agents made for them. The folder a coding run worked in stays on disk. See [Subagents inside a task fire](/guide#subagents-task-fires).

## Editing a task's instructions

Expand a task's row to see its **Instructions**, the description the agent runs on. If the description is stored as a step list (a JSON array of strings), it renders as numbered steps. A plain description, even one spanning several lines, renders verbatim. Click **Edit** to add, remove, reorder, or rewrite steps inline, then **Save** to persist (this updates the task's description). The inline **Channel** editor, and inline editors for the task's **Name** and **Timezone**, live in the same expanded detail. **Timezone** shows only for cron and scheduled tasks. The owning agent is in the **Agent** column.

The same detail has a **Permissions** block:

- **Origin**: the channel the task was created from, which no edit raises; only the **Trust** button beside an origin other than `web` or `voice` raises it to `web`. `web` and `voice` let a fire's dangerous tools follow the [Tool Approvals](/guide#settings-tool-approvals) policy; any other channel, or `unrecorded`, is untrusted, so they fail closed (for a channel origin, unless that policy is `ask`).
- **Model**: *follows the agent* when nothing is pinned: a fire runs on the owning agent's current model, so changing the agent's model changes the task's too. A task created with its own model shows that model instead and always fires on it; if that model's provider is no longer configured, the fire falls back to the agent's model. Only you and the **main** agent can give a task its own model: another agent cannot choose the model its tasks run on. A subagent that a fire starts runs on the same model, unless the Main Agent's spawn names its own or Settings → **Subagents** pins every subagent to one model.
- **Tools**: the `enabledToolNames` allow-list as pills, or *all the agent's tools* when there is none. The list also binds every subagent that a fire starts.

## What a task run looks like

When a task fires, JClaw runs the owning agent with the task description as its input, and lets it run until the task completes or fails. The turn-by-turn transcript is saved as the **run's trace**, not as a chat. A task fire does **not** create an entry on the [Conversations](/conversations) page. Each fire appears in that task's **run history** (expand the task's row on the [Tasks](/tasks) page), and clicking a run there opens its full trace in a side panel. While a run is in flight you can watch it; see *Watching a fire live* below. Failed fires log the error against the run and, when the error is recoverable and no tool has run yet, trigger a retry up to the configured cap.

A task can spawn [subagents](/guide#subagents), including coding runs. The fire starts them and waits for their results. Those runs belong to that task run, not to a chat. You open a coding run's log from the trace panel, and JClaw deletes the runs when the task run goes. A few subagent settings also behave differently in a fire. See [Subagents inside a task fire](/guide#subagents-task-fires).

If you want the task to ping you when it is done, build that into the task description:

> "Every weekday at 9am, summarize my unread Slack DMs and send me the summary on Telegram."

For a **schedule-with-no-LLM** path, pure notifications with no agent turn, schedule a [reminder](/guide#reminders) instead.

## Tips and gotchas

:::tip Name tasks well
Names are how `cancelTask`, `pause`, `deleteTask`, and `runNow` find the right row. "morning-summary" is much easier to address than "task-1742816512". Within an agent, recurring task names are unique; one-shot task names can repeat, and the addressing actions fan out across matches.
:::

:::tip Pause beats cancel for "be quiet for a week"
`pause` keeps the schedule and just no-ops the next fires. `resume` later picks up where you left off without re-typing cron. `cancelTask` is the heavier hammer; reach for it when you are not sure you want the task back.
:::

:::gotcha Tasks survive restarts
A recurring task stays scheduled across server restarts. If you bind a noisy task to a flaky tool, it will keep firing on its schedule. Pause or cancel it from the [Tasks](/tasks) page, or ask the agent to delete it.
:::

:::gotcha Recurring tasks need unique names
The agent rejects a `createTask` call when an agent already has a non-cancelled recurring task with the same name. Use `updateTask` to change the existing row, or `cancelTask` it first.
:::

:::note Per-agent scoping
The `task_manager` tool is scoped to the owning agent. Through it, one agent never sees, pauses, or cancels another agent's tasks, and its `runNow` and `cancelTask` actions only operate on tasks the calling agent owns. On the Main Agent, a guest's turn reaches less: only the tasks and reminders set up from that same chat. A guest is anyone other than you, such as a visitor to a hosted app that uses the Main Agent. Your other tasks are neither listed for them nor changed by them, and the agent answers as if those tasks did not exist. A task you set up on the Tasks page, or one written before this rule, belongs to no chat, so no guest reaches it. The Tasks API is scoped the same way. An agent that has the `jclaw_api` tool reaches only its own tasks, their runs and their transcripts. Only the **main** agent reaches every agent's (see [What jclaw_api lets each agent do](/guide#agents-jclaw-api-permissions)). Its writes go through the same dangerous-action approval as every other `jclaw_api` write. The Main Agent has `jclaw_api`, and any other agent has it only after you switch it on under **Tools** on that agent's [Agents](/agents) page. An agent has `jclaw_api` only on your own turns where you alone read the reply: web chat, voice mode, and your own Telegram, Slack or WhatsApp-Web DM. A fire has it when the task's **Origin** is `web` or `voice`, or when you set the task up in one of those turns. A task someone else set up, or that you set up in a group, fires without it, and so does one edited since in a turn that does not have the tool. **Trust** gives its fires `jclaw_api` back. The same rule decides whether a turn or a fire has the shell (`exec`), and **Trust** gives the shell back too. On the Main Agent, a fire without `jclaw_api` also sees none of your memories, and its prompt leaves out `USER.md` and `BOOTSTRAP.md`, which are about you. **Trust** gives those back too.
:::

:::note Watching a fire live
A task fire does not appear on the [Conversations](/conversations) page. Its transcript is the **run's trace**, not a chat. But you *can* watch it as it runs. Expand the task's row on the [Tasks](/tasks) page: an in-flight fire shows up in the **run history** as a `RUNNING` entry with a live elapsed timer and a one-line preview of its latest step. Click that entry to open the **trace panel**. It fills in turn-by-turn as the fire proceeds (refreshed every couple of seconds), then settles on the complete trace when the run finishes. If the fire started a coding run, the panel lists it at the top under **Coding runs**, with the harness's steps and a **Kill** control while it runs. See [Watching a coding run](/guide#subagents-coding-run-log).
:::

## Where to go next

Tasks fire an agent turn on a schedule. The third outside-the-turn flavor strips even the agent out of the loop:

- [Reminders](/guide#reminders): schedule-with-no-LLM nudges that surface as toasts or Telegram messages.
- [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders): side-by-side comparison.
- [Agents](/guide#agents): to enable `task_manager` on the agents that should be able to schedule work.