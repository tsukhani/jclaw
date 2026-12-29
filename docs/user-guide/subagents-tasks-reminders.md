# Subagents, Tasks, or Reminders?

All three get something done outside your chat. This page helps you pick the right one.

## Choose one {#choose}

Ask yourself what should happen:

- **"Do this now, while we go on."** Ask for a [subagent](/guide#subagents).
- **"Do this work later, or every day."** Ask for a [task](/guide#tasks).
- **"Tell me this later."** Ask for a [reminder](/guide#reminders).

You do not have to name them. Say what you want and when, and the agent picks.

## Compare them {#compare}

| | Subagent | Task | Reminder |
|---|---|---|---|
| **What it does** | A piece of work | A piece of work | Sends you a fixed text |
| **When it runs** | Now | Later, once or repeatedly | Later, once or repeatedly |
| **Costs tokens** | Yes | Yes, at each run | Only when you set it up |
| **Result goes to** | Your agent, in the chat | The channel you chose | A notification in the app, or a Telegram message |
| **If JClaw restarts** | Unfinished work is lost | It stays on its schedule | It stays on its schedule |

## Examples {#examples}

| You say | You get |
|---|---|
| "Research this in the background while we talk." | A subagent |
| "Compare these three options, one helper for each." | Three subagents |
| "Every morning, summarize my Slack messages." | A task |
| "In 30 minutes, run the build and tell me if it broke." | A task |
| "Remind me to pay salaries on the 1st of every month." | A reminder |
| "Remind me in 5 minutes to take the laundry out." | A reminder |

## Use them together {#together}

A task can start subagents, and it can set a reminder:

> "Every weekday at 9am, use three subagents to check Slack, email and my calendar. Send me one briefing on Telegram, then remind me at 11am to read it."

See [Use subagents in a task](/guide#subagents-in-tasks) for what is different there.
