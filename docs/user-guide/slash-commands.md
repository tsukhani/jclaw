# Slash Commands

A slash command is a short word you type at the start of a message, such as `/stop`. It controls the conversation or the agent, instead of asking the agent for something.

## Use a command

1. Type `/` in the message box in [Chat](/chat). A menu shows every command.
2. Keep typing to shorten the list. Use the arrow keys to move.
3. Press <kbd>Enter</kbd> or <kbd>Tab</kbd> to pick a command, then <kbd>Enter</kbd> to send it.

The commands also work on Telegram, Slack and WhatsApp. **On Slack, type `!` instead of `/`**, for example `!help`.

## All commands

| Command | What it does |
|---|---|
| `/new` | Starts a new conversation. The old one stays saved. |
| `/reset` | Makes the agent forget the conversation so far. The messages stay on the page. |
| `/compact` | Summarizes older messages to make room. |
| `/help` | Lists the commands. |
| `/model` | Shows the model in use, or changes it for this conversation. |
| `/think` | Shows or changes how hard the model thinks in this conversation. |
| `/usage` | Shows how much of the model's limit the conversation uses. |
| `/stop` | Stops the current reply. |
| `/queue` | Lists the waiting messages. `/queue clear` drops them. |
| `/interrupt` | Shows or sets whether a new message stops the current reply. |
| `/btw` | Asks a side question while the agent works. The conversation does not change. |
| `/side` | Starts a side conversation next to this one. Web chat only. |
| `/subagent` | Lists, checks or stops the subagents of this conversation. |
| `/prompt` | Finds a saved prompt from your [Prompts](/guide#prompts). |
| `/history` | Finds a message you sent in this conversation. Web chat only. |

On Telegram, `/start` opens a new conversation, and the agent introduces itself.

## Change the model or thinking {#model-and-think}

These commands change this conversation only. The agent keeps its own defaults. In web chat, type `/model` and a space to pick from a list.

| Type | Result |
|---|---|
| `/model <provider>/<id>` | Switches to that model, for example `/model openrouter/google-flash-preview`. |
| `/model status` | Shows everything about the model in use: limits, abilities and price. |
| `/model reset` | Goes back to the agent's model. |
| `/think <level>` | Sets a level that the model offers. `/model` lists them. |
| `/think off` | Turns thinking off. |
| `/think reset` | Goes back to the agent's setting. |

If the new model has a smaller limit than the conversation needs, JClaw warns you. The oldest messages are then left out.

## Make room with /compact {#compact}

Use `/compact` when the meter in Chat is nearly full. It keeps the newest messages and summarizes the rest. The reply says how many messages it summarized. Your messages stay saved.

To keep one topic in focus, add a hint: `/compact focus on the login problem`.

Each summary costs model calls. If you want the agent to start from nothing instead, use `/reset`.

## Stop a reply or clear the queue {#stop-and-queue}

`/stop` ends the current reply, and the next waiting message runs. In a voice conversation it drops the waiting messages too. It cannot stop a reply in an app's conversation.

`/queue clear` drops the waiting messages, and the current reply goes on. Dropped messages never run.

:::gotcha Dropping other people's messages
In web chat, `/queue clear` on a Telegram, Slack or WhatsApp conversation drops the messages of the people there. JClaw does not tell them.
:::

In a group or a Slack channel:

- `/queue` shows and drops only your own messages.
- `/stop` ends only the reply to your own message. The owner can stop any reply.

## Choose whether new messages interrupt {#interrupt}

On Telegram and Slack, your new message stops the reply to your last one, and the agent answers both messages. The stopped reply is deleted, but it has already used a model call. Type `/interrupt off` to make new messages wait, and `/interrupt on` to go back.

The choice applies to that chat, and `/new` keeps it. In a group, a new message stops only the reply to the same person. Only the owner can change the setting.

In web chat, `/interrupt` sets **Always interrupt** in the Queue, which is off until you turn it on.

On WhatsApp, `/interrupt` only shows the setting. It is off until you turn it on for the connection: see [Messages while an agent is busy](/guide#channels-busy). While it is off, use `/stop`.

## Ask a side question with /btw {#btw}

`/btw what are you working on?` gets an answer while the current reply goes on. The agent answers from the conversation so far and uses no tools. The conversation does not change, so later replies do not see the question.

In web chat, the answer shows under **By the way** in the **Activity** panel. From there you can copy it, or press **Continue as a side conversation**.

JClaw keeps the last 20 answers of each conversation. They go away after a restart, after `/reset`, or after a day with no side question. Copy an answer that you want to keep. Each one costs a model call.

## Start a side conversation with /side {#side}

`/side which invoices are overdue?` starts a new conversation with the same agent. It begins with a copy of this one and can use the agent's tools. It runs while the current reply goes on, and it costs what any other reply costs.

It shows in the **Side** list of the Queue as **Running**, **Answered**, **Included** or **Failed**. Click it to open it in a new tab.

Nothing comes back until you press **Include**. That sends its latest answer to this conversation as a message from you. The side conversation stays when you delete this one.

It works only in conversations that began in web chat. Service agents take neither `/btw` nor `/side`.

## Find an earlier message with /history {#history}

Type `/history` and a space in web chat. A list shows the messages you sent in this conversation, the newest first, up to 100. A message you sent more than once shows once.

Type some words to search the messages. Each one must hold every word you type. Pick a message, and its text goes into the message box. Change it if you want, then send it.

The list also holds your messages that are still waiting. It leaves out commands and messages with only files.

To step through the same messages without a list, use the <kbd>↑</kbd> key. See [Send a message again](/guide#chat-send-again).

## Check on subagents {#subagent}

`/subagent` lists the subagent runs of this conversation, with their numbers. Then use a number:

| Type | Result |
|---|---|
| `/subagent info <id>` | Shows the details of the run. |
| `/subagent log <id>` | Shows the events of the run, such as its start and end. |
| `/subagent history <id>` | Shows its messages. |
| `/subagent kill <id>` | Stops it. |

The [Subagents](/subagents) page shows the same runs.

## Who can use each command {#who-can-use}

In web chat, you can use them all. On a channel, some answer only the owner. Everyone else gets "Only the operator can use this command."

| Command | Who can use it on a channel |
|---|---|
| `/subagent`, `/prompt`, `/btw` | Owner only |
| `/model` with a new model or `reset`, `/interrupt on`, `/interrupt off` | Owner only |
| `/new`, `/reset`, `/compact`, `/think` | Everyone, but only the owner in a Telegram or WhatsApp group |
| `/side`, `/history` | Nobody. They work only in web chat. |
| All others | Everyone |

The owner is the person whose user id or phone number is saved on the [channel](/guide#channels) connection.

:::gotcha Two connections have no owner
A WhatsApp Cloud API connection never has an owner. A Slack connection has none until you save an owner user id. The owner-only commands then refuse everyone, you included.
:::
