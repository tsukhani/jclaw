# Tasks

A task is work that an agent does later, or again and again, without you. Use one for jobs such as a morning summary. If you only want a message at a set time, use a [reminder](/guide#reminders), which costs no tokens.

## Create a task {#create}

Ask an agent in [Chat](/chat):

> "Every weekday at 9am, summarize my unread Slack messages and send me the summary on Telegram."

The task then appears on the [Tasks](/tasks) page. You can change it there, but you cannot create one there.

A good request says:

- when to run
- what to do, step by step
- where to send the result (otherwise it goes to the chat where you asked)
- what the task must never do

The agent needs the `task_manager` tool. Switch it on under **Tools** on the agent's [Agents](/agents) page. Each run is a full agent turn, so it costs tokens.

An agent sees and changes only its own tasks. Its recurring tasks need different names.

## Choose a schedule {#schedule}

Say when the task should run in your own words. The agent turns that into one of these forms:

| You say | Schedule | Runs |
|---|---|---|
| "Now" | `now` | Once, at once. |
| "In 30 minutes" | `30m`, `2h`, `1d` | Once, after that time. |
| "On June 13 at 3pm" | `2027-06-13T15:00` | Once, at that moment. |
| "Every 30 minutes" | `every 30m`, `every 2h`, `every 1d` | First at once, then again that long after each run ends. |
| "Every weekday at 9am" | `0 0 9 * * 1-5` | At set times. This is a cron schedule. |

One minute is the shortest time that `every` takes.

### Cron syntax {#cron-syntax}

A cron schedule has six fields. The first one is seconds:

```text
second  minute  hour  day-of-month  month  day-of-week
```

| Schedule | Runs |
|---|---|
| `0 0 9 * * 1-5` | Monday to Friday at 9:00 |
| `0 */15 * * * *` | Every 15 minutes |
| `0 30 18 * * 5` | Fridays at 18:30 |
| `0 0 9 L * *` | The last day of each month at 9:00 |
| `0 0 9 * * 1#2` | The second Monday of each month at 9:00 |
| `@hourly`, `@daily`, `@weekly`, `@monthly`, `@yearly` | At the start of each one |

JClaw refuses a schedule with five fields, as other systems use. Put `0 ` in front of it.

:::gotcha A fixed date repeats every year
A cron schedule with a day and a month runs again each year. For one day only, use a date such as `2027-06-13T15:00`.
:::

### Timezones {#timezones}

A date or a cron schedule uses the first of these that is set:

1. the task's own **Timezone**
2. **defaultTimezone** in Settings › **Tasks**
3. Settings › **Timezone**

Use a name such as `Asia/Kuala_Lumpur`. JClaw refuses an offset such as `UTC+8`, because an offset does not follow daylight saving time.

## Find a task {#page}

The [Tasks](/tasks) page lists the tasks of every agent. The two icons beside the title switch between a table and a calendar.

Type words in the filter bar to search names and instructions, or use a key:

| Filter | Finds |
|---|---|
| `status:PAUSED` | Tasks with that status |
| `type:CRON` | One type: `IMMEDIATE`, `SCHEDULED`, `INTERVAL` or `CRON` |
| `agent:morning-bot` | Tasks of one agent |
| `transcript:"daily briefing"` | Past runs whose text has those words |

### See what a run did {#runs}

1. Click the task's row to open it.
2. Under **Run history**, click a run. A panel shows every step, and updates while the run works.

Runs are not on the [Conversations](/conversations) page.

## Run, pause, cancel or delete a task {#run-now}

Use the buttons at the end of the row. Which ones you see depends on the status.

| Button | What it does |
|---|---|
| Run once | Runs a recurring task now. A cron schedule does not change. |
| Cancel the running fire | Stops the run that is working. The task keeps its schedule. |
| Pause | Stops new runs until you press it again. |
| Cancel | Stops a one-time task from running. The task stays in the list. |
| Re-enable | Puts a canceled task back on its schedule. A one-time task whose time has passed runs at once. |
| Retry | Runs a failed or lost task again at once. |
| Delete | Deletes the task and all its runs. You cannot undo this. |

You can also ask the agent: "Pause the morning summary" or "Run it now."

- **Pause** suits a short break. If a one-time task's moment passes while it is paused, it runs as soon as you resume it.
- Stopping a run also stops the subagents and the command that it is running.
- Stopping the run of a one-time task, with **Stop** in the chat's **Activity** panel, also cancels the task. It does not run again on its own. A task that had already completed or failed keeps that status.
- Deleting a task also deletes its subagent and coding runs. The folder that a coding run worked in stays.
- Deleting an agent deletes its tasks.

### Run a task from chat {#run-from-chat}

When an agent runs a task for you, a notice in the chat says how it ended. The result itself goes only where the task sends its results. A paused task does not run.

## What each status means {#status}

| Status | Meaning | What to do |
|---|---|---|
| `PENDING` | A one-time task is waiting to run. | Nothing. |
| `ACTIVE` | A recurring task is waiting for its next time. | Nothing. |
| `RUNNING` | It is working now. | Open it to watch. |
| `PAUSED` | You paused it, or JClaw did after failed runs. | Press Pause again to resume. |
| `COMPLETED` | A one-time task finished. | Nothing. |
| `FAILED` | A one-time task failed for good. | Read the error, then press Retry. |
| `CANCELLED` | It was canceled, or it is a one-time task whose run was stopped. | Press Re-enable if you want it back. |
| `LOST` | JClaw stopped during the run. | Wait a few minutes. It then becomes `FAILED` or `ACTIVE`. |

## Change a task {#edit}

Open the task's row. You can edit its **Name**, **Instructions**, **Channel** and **Timezone**. For the schedule, the tools or the model, ask the agent.

**Channel** is where results go:

| Value | Where the result goes |
|---|---|
| `web:` and a number | That chat in the app |
| `telegram:12345` | A Telegram chat |
| `slack:#general` | A Slack channel |
| `whatsapp:+15551234567` | A WhatsApp number |
| `tool:send_gmail_message` | The agent sends it with that tool |
| `none` | Nowhere. It stays in the run history. |

### Check what a task may do {#permissions}

The open row has a **Permissions** part:

- **Origin** is where the task was made. In a task from `web` or `voice`, dangerous tools follow [Tool Approvals](/guide#settings-security-tool-approvals). From another channel, they are refused unless you chose **Ask** there. With `unrecorded`, they are always refused.
- **Model** says *follows the agent*, or names the task's own model. Only you and the Main Agent can give a task its own.
- **Tools** lists what the task may use. To limit it, ask: "Let this task use only `web_search`."

A task that someone else made, or that you made in a group, also runs without the shell and `jclaw_api`. On the Main Agent, it does not see your memories either.

:::gotcha Trust gives a task your rights
**Trust** lets a task from another channel use dangerous tools as if you made it in the web chat. Read its instructions first.
:::

## When a run fails {#failures}

After a passing problem, such as a network error or a rate limit, JClaw tries again up to three times. It waits at least 30 seconds, then one minute, then five. It does not try again once the run has used a tool, so that nothing is done twice.

After that, a one-time task becomes `FAILED`. A recurring task waits for its next time. To get a message about failures, set up **Alerts** in [Settings](/guide#settings).

A recurring task goes on however often it fails. To pause it instead, set **pauseAfterFailedOccurrences** in Settings › **Tasks** to a number of failed runs in a row.

If JClaw stops during a run, it does not start that run again. A one-time task becomes `FAILED`, and you can press Retry.

### Time limits {#time-limits}

These are in Settings › **Tasks**. 0 turns a limit off.

| Setting | Default | Stops a run that |
|---|---|---|
| **fireIdleSeconds** | 600 | does nothing for this long |
| **fireMaxDurationSeconds** | 1800 | takes longer than this in total |

A one-time task that reaches a limit does not run again on its own. A recurring task waits for its next time.

## How long tasks are kept {#retention}

- JClaw keeps the ten newest runs of each task.
- It deletes a finished, failed, canceled or lost task 30 days after the last change. Set **retentionDays** in Settings › **Tasks**, where 0 keeps them forever.
- **Reset stats**, at the top of the page, deletes the finished runs of all tasks. The tasks stay.

To keep a result, have the task save it to a file or send it to you.

## Where to go next

- [Reminders](/guide#reminders): get a message at a set time.
- [Use subagents in a task](/guide#subagents-in-tasks): split a task's work.
- [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders): pick the right one.
