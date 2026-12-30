# Logs & Dashboard

The [Dashboard](/) shows what JClaw is doing now and what it costs. The [Logs](/logs) page shows what happened, one event at a time. Start here when an agent does not answer, or when you want to know where your money goes.

## Find out what went wrong {#use-cases}

Open [Logs](/logs) and set **Level** to **ERROR** first. Most problems show as one clear error line. Then narrow it down:

| Question | Look at |
|---|---|
| Why did my agent not reply? | Categories `llm` and `agent` |
| Did a message arrive from Telegram, Slack or WhatsApp? | Category `channel` |
| Did my task run? | The **Tasks** group |
| Did a subagent stop or time out? | The **Subagents** group |
| Why did a tool fail? | Category `tool`, then search for the tool's name |
| What did an agent change in JClaw? | Category `jclaw_api` |

You can also ask the Main Agent what went wrong. It can read JClaw's log files, but not change them. What it reads goes to its model's provider.

If JClaw runs out of memory, it saves a copy of its memory in `data/heap-dumps/`. That file can hold your passwords and keys, so no agent can read it. Don't share it.

## The Logs page {#logs}

Three filters work together: **Category**, **Level** and **Search**. Search looks in the message text. The page updates every 5 seconds. Untick the box at the top right to hold it still.

A row with an arrow has more detail. Click the row to open it. A row with a hollow circle has none.

JClaw deletes events after 30 days. You can change this in [Settings](/guide#settings). The page has no export, so copy what you need to keep.

### What the logs say about you

The logs do not hold whole conversations. They do hold the start of some messages, and the start of what tools were given and returned.

JClaw replaces passwords, keys and tokens with `[redacted]`. It finds them by their name or their usual form, so a secret with neither can still appear. Read a log before you share it.

:::gotcha Conversations are not masked
If an agent used a key in a command, the conversation still shows it in full.
:::

## The Dashboard

Five cards show your agents, conversations, channels, tasks and reminders. The numbers for tasks and reminders update every 5 seconds.

| Card | What to know |
|---|---|
| **Agents** | **Size** is the disk space of all workspaces. It turns amber above 10 GB. |
| **Channels** | It counts Telegram, Slack and WhatsApp once each. The web chat is not counted. |
| **Tasks** | **Active** tasks repeat, **Running** tasks run now, and **Pending** tasks wait for their time. |

The panels below the cards are explained in the next sections. Most of them can show the last 7 days, the last 30 days or everything, for one agent or channel.

### Chat Cost

This panel shows the tokens you used and what they cost. It has up to three parts:

| Part | What it shows |
|---|---|
| **Subscription** | The fee for the period you chose, shared over the models you used. It is not a bill from the provider. |
| **Per-token** | What each model cost. JClaw uses the provider's bill when there is one. Otherwise it multiplies tokens by the list price. |
| **Free** | Models that cost nothing, such as those on your own machine. A model with no price entered is here too. |

A dash (**—**) means that JClaw does not know the cost. Point at a figure to see how it was worked out.

**Outside turns** covers calls that JClaw makes by itself, for example to shorten a long conversation or to save memories.

**CSV** downloads the figures. The trash can starts the count again from now. It does not ask first, and it keeps your conversations and their own costs.

### Is Ollama Cloud worth its fee? {#ollama-cloud-s-money-s-worth}

Open the arrow on the Ollama Cloud tile. **Money's worth** compares your fee with what the same work would cost if you paid per token:

- **Worth it**: paying per token would cost at least as much as the fee.
- **Not worth it**: paying per token would cost less.
- **Can't tell**: some models have no published price.

Enter your monthly fee and start date in [Settings: Providers](/guide#settings-providers) first. Without the fee, there is nothing to compare.

These figures count only this JClaw. A block marked **Whole account** counts every key and device on your Ollama account. On a credit plan, the tile warns you when this JClaw makes up more than 75% of what the account spends.

### Circuit Breakers {#circuit-breakers}

When a provider or MCP server keeps failing, JClaw stops calling it for a short time. That way agents fail fast, or move to their fallback model, and do not wait. This panel appears only while something is stopped.

| State | What it means |
|---|---|
| **OPEN** | JClaw is not calling it. It tries again after a short wait. |
| **HALF OPEN** | JClaw is trying a few calls. If they work, all is normal again. |

The row says why: repeated failures, slow answers, or **isolated by you**. Press **Restore** to use it again now.

**Test your fallback.** Open the provider in [Settings](/settings?section=providers) and press **Isolate**. Send the agent a message and check that its fallback model answers. Then press **Restore**.

JClaw can also message you when a breaker opens. See Alerts in [Settings](/guide#settings).

### Chat Performance

This panel shows where the time in a reply goes. Compare **p50**, a normal turn, with **p99**, the slowest 1 in 100. Three rows tell you most:

- **Time to first text**: how long you wait before the answer starts.
- **Tool execution**: how long tools take.
- **Total**: the whole turn.

**Counts** shows how much work a turn takes. If **LLM calls / turn** goes up after you change an agent, the agent now costs more for each reply.

The channel **browser** is not about chat. It shows how fast this web page reacts to your clicks.

The trash can deletes all of these measurements, not only the ones you filtered. It does not ask first.

### Chat Compression

JClaw shortens tool results, which saves tokens. It shortens a very large result before the model reads it, and the others once the work on a reply has grown long. If the agent needs the full text, it fetches it back.

Look at **Fetch-back rate by tool**. A tool with a high rate usually needs its results in full, so compression does not help it. You choose which agents use compression on their [Agents](/agents) page.

**First-call cache** shows how much of each prompt the provider had already stored. Stored text is cheaper, so a high number is good.

The trash can deletes all of these figures. It does not ask first.

### Recent Activity

The last 10 events, updated every 5 seconds. A switch shows other lists:

- **Video jobs**: videos being made.
- **Scrape jobs**: the latest background [scrapes](/guide#scrapes).
- **Coding runs**: the latest [coding runs](/guide#coding-runs). Click a name to see its log.

## Where to go next

- [Settings](/guide#settings): alerts, and how long logs are kept.
- [Settings: Providers](/guide#settings-providers): what to do when a provider fails.
