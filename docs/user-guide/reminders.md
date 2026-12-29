# Reminders

A reminder is a message that you get at a set time, word for word. No agent runs when it arrives, so it costs no tokens then. If an agent should do some work at that time, use a [task](/guide#tasks).

## Create a reminder {#create}

Ask an agent in [Chat](/chat):

> "Remind me to take the laundry out in 30 minutes."

> "Remind me tomorrow at 9am to pay salaries."

> "Every Monday at 10am, remind me about the team meeting."

The agent needs the `task_manager` tool. Switch it on under **Tools** on the agent's [Agents](/agents) page.

You see exactly the text that the agent saved. If it reads like an order to the agent, such as "Tell the user to call Anna", ask for a new wording.

With a length of time, such as "every 2 hours", the first reminder comes as soon as you set it. The next one comes two hours later. Reminders take the same schedules as [tasks](/guide#tasks-schedule).

## Choose where it arrives {#where}

A reminder comes back to the chat where you asked for it. To send it somewhere else, say so.

| Where you ask | What you get |
|---|---|
| The web chat | A small window at the top right of JClaw. It stays until you answer it. |
| Telegram | A message in that chat, starting with "🔔 Reminder:". |
| Slack or WhatsApp | Nothing. Ask for the web app or Telegram instead. |

For Telegram, the agent needs a Telegram connection. See [Channels](/guide#channels).

:::gotcha Slack and WhatsApp reminders do not arrive
JClaw cannot send reminders there, and nothing in the chat tells you. To get a message on Slack or WhatsApp at a set time, ask for a [task](/guide#tasks).
:::

## Answer a reminder {#answer}

In the web app, each reminder has these buttons:

| Button | What it does |
|---|---|
| **Mark as seen** | Closes this one. A repeating reminder comes again. |
| **Reply in chat** | Closes it, and opens the agent's chat with the reminder quoted. |
| ✕ | The same as **Mark as seen**. |
| Trash (**Delete reminder**) | Deletes the reminder itself. A repeating reminder never comes again. |

## Change, pause or delete a reminder {#change}

The [Reminders](/reminders) page lists all reminders that are waiting or kept.

- **To change one**, ask the agent: "Move my salary reminder to 10am."
- **To pause one**, ask the agent: "Pause the Monday reminder." The page has no pause button.
- **To delete one**, press the trash icon at the end of its row.
- **To delete several**, press the trash icon at the top of the page, select them, and press **Delete N**.

Deleting a reminder here also deletes its past notifications. You cannot undo it.

### Keep a one-time reminder {#auto-delete}

JClaw deletes a one-time reminder once its time has come. A notification you got stays until you close it. To keep the reminder, clear its box in the **Auto-delete** column.

JClaw deletes it even when it could not be delivered. See [When a reminder does not arrive](/guide#reminders-problems).

Repeating reminders stay until you delete them.

## Read the Reminders page {#page}

| Column | What it shows |
|---|---|
| **Reminder** | The name. Open the row to read the text. |
| **Schedule** | How often it comes, or how long until it comes. |
| **Status** | The same values as for [tasks](/guide#tasks-status). |
| **Channel** | Where it arrives. |
| **When** | The time of the next one. |
| **Fired** | When it last ran. |

A paused reminder still shows `ACTIVE` or `PENDING` here. Type `status:PAUSED` in the filter bar to find it.

## When a reminder does not arrive {#problems}

| What you see | What to do |
|---|---|
| **Channel** says `web (auto)` | The reminder has no place to go. Delete it, and ask for it again in chat. |
| **Channel** says `slack` or `whatsapp` | Ask for it again, for the web app or Telegram. |
| The reminder is gone, and nothing came | Look on the [Logs](/logs) page for `TASK_DELIVERY_FAILED`. It gives the reason. |
| **Channel** says `telegram`, and nothing came | Check the agent's Telegram connection on the [Channels](/channels) page. |
| **Fired** shows "—" | It has not run yet. Check **When**, and whether it is paused. |
| It came at the wrong hour | Check the [timezone](/guide#tasks-timezones). |

A reminder made through the API needs a `delivery` value, such as `telegram:12345`. Without one, it arrives nowhere.

## Where to go next

- [Tasks](/guide#tasks): have an agent do work on a schedule.
- [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders): pick the right one.
