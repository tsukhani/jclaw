# Logs & Dashboard

Two read-only views show what JClaw is doing now and what it did recently.

- The [Dashboard](/) is the home page. Its stats and live panels cover agent, conversation, channel, and task counts, plus chat performance, cost, compression, circuit breakers, and recent activity.
- The [Logs](/logs) page is a filterable, searchable event stream for everything that happens server-side.

## Dashboard

The [Dashboard](/) is the first thing you see after signing in. Five stat cards sit at the top. The panels sit below them: Chat Cost, Circuit Breakers, Chat Performance, Chat Compression, and Recent Activity.

### Stat cards

| Card | What it shows |
| --- | --- |
| **Agents** | Two sub-stats: **Active** (enabled agents / total agents) and **Size**, labeled with its unit, such as **Size (in GB)**. Size is the disk footprint of the agents' shared workspace. It turns amber past 10 GB, so a runaway file shows up without a shell. JClaw counts it again at most once a minute: until the new count is ready, the card shows the last one, then updates by itself. |
| **Conversations** | A cumulative count of all conversations. Labeled **Total**. |
| **Channels** | The number of channel types that have at least one enabled binding. Telegram, Slack and WhatsApp each count once, however many bindings they have. The in-app web chat is deliberately excluded, so the number matches the cards on [Channels](/channels). |
| **Tasks** | Three sub-stats side by side: **Active** (recurring `CRON` / `INTERVAL` in steady state), **Running** (currently firing), **Pending** (`SCHEDULED` / `IMMEDIATE` waiting). |
| **Reminders** | Two sub-stats: **Active** (recurring reminders) and **Pending** (one-shot reminders waiting to fire). |

The Tasks card splits three ways on purpose. You want to see `RUNNING` tick up and back down during a fire, without going to the Tasks page.

### Refresh cadence

The Tasks and Reminders sub-stats, plus two panels, refresh in lockstep on a **5-second tick**. The two panels are Chat Performance and Recent Activity. Chat Cost refreshes once a minute. Circuit Breakers polls on its own 10-second tick. Chat Compression is not on a tick at all. The Agents, Conversations, and Channels cards load once per visit. The page polls in the background as long as it is open, so you can watch a task fire and see the numbers move without a manual reload.

### Chat Cost

This panel shows persisted token usage and dollar cost, aggregated across your conversations and scheduled task runs. A task run's cost shows under the channel `task`. A `/btw` side answer's cost shows under its conversation's channel. Header controls:

- **Filters**: a **7d / 30d / All** window (default 30d); Agent (**All agents** or one agent); Channel (**All channels**, or any channel that has cost data in the window. The list is built from the data, not fixed).
- **View**: table or bar chart.
- **CSV**: download the per-model breakdown.
- **Reset** (the trash icon, **Reset chat cost**): start the figures over from now. It deletes nothing: your replies keep their usage records, and each reply still shows its own speed and cost. After a reset, every window counts only usage from that moment on, and a subscription's fee only for the days since then, so the 30d window shows the full monthly fee again 30 days after the reset. Ollama Cloud's money's-worth verdicts can count from the subscription's start date instead (see **Measure from** below). The panel shows the date it counts from. It asks no confirmation.

When you have a subscription provider configured, such as Ollama Cloud, a **Subscription** subsection renders first. It shows each subscription's fee for the selected window: the monthly fee × the window's days ÷ 30, counted from the later of the subscription's start date and the last reset (see **subscriptionStartedAt** in [Settings → LLM Providers](/settings?section=providers)). Each subscription has a tile. When two or more subscriptions were used in the window, click a tile to narrow the view to that provider, and click it again to clear. A tile for a subscription without published rates also shows its effective rate per million tokens and, when per-token providers were used too, the monthly tokens above which it is the cheaper option; hover, focus or tap either figure to see how it is worked out. A subscription you did not use in the window still gets a row, marked **no usage**, with its fee, and a bar in the chart. This is true even when nothing was used at all. So, with no agent or channel filter, the subscription **Total** is everything you paid over the window. When you filter by agent or channel, you see that agent's or channel's share instead. The table's **Fee share** column is the fee for the window split across its models by their tokens, across every agent: it is not what the provider charged, and a label above the table says these are this instance's turns since the window's start or the last reset. Subscriptions the filtered view did not use are left out, and the **Total** is the sum of the shares. The **Per-token** subsection below covers everything billed on usage. It has its own provider chips, one per provider (total spend and average $/1M tokens). Hover, focus or tap the average to see how it is worked out. They narrow the view the same way, when two or more providers were used. A turn's cost is what the provider billed, when it reported a bill, and otherwise the model's list price times its tokens. When some of a model's turns were billed or had no price, hover, focus or tap its cost to see how much was billed and how much is estimated, and how many turns had no price. When its billed turns cost at least 1% and at least $0.0001 more or less than the same turns' estimate, list price times tokens or the matched host's price, a chip beside the cost shows the difference, as on a reply's cost (see [Per-message usage](/guide#chat-per-message-usage)). If JClaw has neither a price nor a bill for a model, its cost shows **—**, because the cost is unknown. The model calls JClaw makes outside a turn (a compaction summary, a conversation's topics, memory capture, the checklist close-out, the Chrome bridge's finder) count in the **Per-token** and **Free** tables and the **Combined total** too, priced as a turn is, under the agent and channel **Outside turns**: their tokens and cost add to their model's row, and they never add a turn. Filtering by an agent leaves them out, and the channel filter's **Outside turns** shows them alone. JClaw counts them from the moment it first recorded one. A subscription's own calls are counted in its card's share instead.

#### Ollama Cloud's money's worth

Once the nightly price refresh has read Ollama's published per-model rates (see **Pricing** in [Settings → LLM Providers](/settings?section=providers)), Ollama Cloud's tile shows its plan and monthly fee. On a credit plan a short bar under them warns when this JClaw instance is more than 75% of your whole Ollama account's spend (**80% of the account's spend since charging began**). The verdicts described below, and the share whatever its size, are in the tile's card. The arrow button at the tile's corner (**Show Ollama Cloud details**) opens its card below the tiles, and closes it again. The card starts closed, one card is open at a time, and the panel remembers which one you left open. Clicking the tile itself narrows the view, as above, and does not open the card. The card answers one question: would your Ollama Cloud turns have cost more than the fee if you paid Ollama per token? Each turn is priced at its model's input, cached-input and output rates; where Ollama gives no price for one kind of token (a "-" on its page), only those tokens are left out. The ⓘ beside **Money's worth** says when the rates were last read. Where Ollama offers off-peak rates, a turn that ran outside 12:00–18:00 UTC on a weekday, or on a weekend, is priced at those. A model whose name ends in a tag, such as `deepseek-v4.1-flash:1214`, takes its base model's rates.

- **This instance and the whole account** (a credit plan only) comes first. Your Ollama account can be shared by other keys and devices, so Ollama's own figures count more than this JClaw instance. This section puts the two side by side over the same span: from the start of the billing period, or from when Ollama began charging your account in dollars if that is later, to Ollama's last reading. The reset and **Measure from** do not move it, because Ollama's count knows of neither. The large figure is this instance's share of what Ollama counts, and its ⓘ says what each side counts: **This instance** is its turns, its other model calls and its Ollama web searches, at Ollama's rates; **Rest of the account** is the difference, other keys and any use this instance did not price; **Whole account** is Ollama's count. A bar below shows the split: this instance in Ollama Cloud's color, the rest of the account in gray, and the same two colors mean the same thing everywhere on the card. With a monthly fee set, a tick on the bar marks the fee for the span (**Fee $7.67**), so spend past the tick beats the fee; when the whole account has spent less than the fee, a dashed box runs from the bar's end to the tick. The legend under the bar gives each side's spend and, with a fee, that spend divided by the fee (**This instance $8.93 · 1.16×**). **By model** lists each model in Ollama's history over the span with this instance's part of what the account spent on it, most spent first, so a model only other keys use shows **0%**. A **—** for this instance marks what JClaw has no price for, and one for the whole account a model Ollama's history names no charge for; hover, focus or tap it to see which. Besides its turns, this instance's figure counts the model calls no turn records (a compaction summary, a conversation's topics, the Chrome bridge's finder, memory capture), priced like a turn, and its web searches through Ollama, at what Ollama charged the account for one search on average over the rows by model, since Ollama publishes no price for a search and charges different amounts. Under **This instance** in the legend, a line counts them (**117 turns · 16 calls · 15 searches**), and its ⓘ says what a call is. JClaw counts these calls and searches from the moment it first recorded one, and that ⓘ says when while that is inside the span. Ollama bills a search to the account of the key in **search.ollama.apiKey**, so the searches count toward this account only when that key belongs to it. JClaw keeps these records unless **usage.outOfTurn.retentionDays** sets a number of days. Ollama's history comes in days, or in hours over the last day, so on the first day of a billing period these rows can start where Ollama's day starts. When one of Ollama's days carries no dollar figures, as the day it began charging an account can, the rows start after that day. **By model** names either start (**from 23 Dec 2026 · 8 am**), with the reason in its ⓘ. Before Ollama has counted any spend, the section shows **—** and no share, never **0%**. When some of this instance's tokens have no published price, or its searches no price yet because Ollama's history shows no charged search, the share carries **≥**, and its ⓘ says why. While JClaw is still reading Ollama's history, as on the first visit after JClaw starts or after Chat Cost has been closed for ten minutes, the section shows **Reading Ollama's usage history…** in place of the share, its bar and the rows by model, and the tile shows no warning. Chat Cost asks again every two seconds until the history arrives. When this instance's estimate is above Ollama's count, the share shows **100%** and the rest of the account **$0.00**, and its ⓘ says by how much. Once the plan's included credit for the period is used up, **Credits used** stops at the allowance while the account spends on, so the section takes both sides from Ollama's history by model instead, over that history's span (**From Ollama's history**), and its ⓘ says so; until that history is read, it shows no share and says why.
- Every figure is this instance's unless its block is marked **Whole account**: your whole Ollama account, every key and device.
- **Money's worth** shows three verdicts at once, for **Last 7 days**, **Last 30 days** and **All**, whatever window you picked. **Worth it**: the value at Ollama's rates is at least that window's fee. **Not worth it**: the value is less, or no Ollama Cloud turn ran. **Can't tell**: the value is less, but some tokens ran on a model Ollama gives no price for, so the value is only a lower bound and its figures carry **≥**. Each verdict shows the value divided by the fee, the difference, and both amounts. Hover, focus or tap a verdict to see the dates it covers and how its fee is worked out.
- Each window's fee is the monthly fee × the window's days ÷ 30, counted from the later of the subscription start date and the last reset. **All** counts from the start date, and its label says so (**All · since Mar 17**). A start date or reset inside the last 7 or 30 days cuts that window too, and its label says where it starts (**Last 30 days · since Dec 12**). With no start date set, **Last 7 days** and **Last 30 days** keep their full length, and **All** counts from the first Ollama Cloud turn (**All · since first turn**), or, before Ollama Cloud has run any turn, from the first turn of any provider, so its fee and its **no usage** row stay; the card says so, with a link to set the date (see **subscriptionStartedAt** in [Settings → LLM Providers](/settings?section=providers)).
- **Measure from**, beside **Money's worth** once a monthly fee and a start date are set, picks where the verdicts start. **The last reset**, the default, counts them as above. **Your start date** counts them from the start date whatever the reset: **Last 7 days** and **Last 30 days** start at the later of their own start and the start date, and **All** at the start date, each with its fee for those days. It moves only the verdicts: the share of the account, the figures below them, the **Subscription** table, its **Total** and the **Combined total** still count from the reset, and each verdict's tip says so. The choice is kept for each subscription.
- **Billing period** (a credit plan with a monthly fee only) is a fourth verdict, below the three. It weighs the credit Ollama counts as spent this period, as **Credits used** reads it, against the fee so far: the monthly fee × the days from the period's start to that reading ÷ 30, at most the period's length. When Ollama began charging your account in dollars after the period started, the fee counts from that moment instead, and the row names it (**$1.57 fee since charging began 22 Dec 2026 · 11 am**). JClaw learns that moment from Ollama's last 24 hours of hourly history, so an instance that was not running within a day of the change keeps counting from the period's start. Its label names the days so far (**Billing period · 5 of 31 days**). **Worth it**: the credit spent is at least the fee so far. **Not worth it**: it is less. It is Ollama's own count, not an estimate, so this verdict is never **Can't tell**. The count is for your whole Ollama account, every key and device, use outside JClaw included, and the row is marked **Whole account**; this instance's part of it is **This instance and the whole account**, above. Without a reading from Ollama, the row is not shown. Hover, focus or tap it to see the period's dates and how the fee so far is worked out.
- With no monthly fee set, there is nothing to weigh the value against: the card shows no verdicts and asks for the fee, with a link to **subscriptionMonthlyUsd** in Settings.
- The card counts every agent and channel. The agent and channel filters narrow only the tables below it, and under a filter the card says so. Under a filter, the **Subscription** table's **Total** is that agent's or channel's share of the fee, while each verdict still weighs the whole fee.
- Below the verdicts are the selected window's figures. **Fee** is its fee. **At Ollama's rates** is what its turns would cost pay-as-you-go. **Effective rate** is the fee ÷ every token Ollama Cloud served. **Pays for itself at** is the number of tokens a month at which the monthly fee buys what those tokens would cost at Ollama's rates, with this window's mix of models and cache share. Its tip gives the number of tokens a month JClaw runs at this window's pace.
- **Credits used** (a credit plan only) is Ollama's own count of the plan's included credit used this period, for your whole account, as the Ollama Cloud card in Settings reads it, read again each time the panel refreshes. It is marked **Whole account**, and its tip points to **This instance and the whole account** for this instance's part of it. A session and weekly plan is not billed at these rates, so on that plan the card says they show what the same turns would cost pay-as-you-go.
- **By model, at Ollama's rates** lists each model with turns in the window: its tokens, the share that was cached input, its value, its rate per 1M tokens, and the tokens a month at which the fee would pay for itself on that model alone. A model Ollama gives no price for shows **—**. Hover, focus or tap a value to see the model's input, cached-input and output tokens, rates and costs, and how much of it ran off-peak.

With no agent or channel filter, and **Measure from** at **The last reset**, the fee in the **Subscription** table and the **Combined total** is the same fee the verdicts weigh. The verdicts count only this instance's turns: use of the same Ollama account by other keys is not in the value. How much of the account's spend this instance is shows in **This instance and the whole account**.

The **Free** subsection lists the models that cost nothing to use, at $0.00. These are models you host yourself, such as one on llama.cpp, LM Studio or a local Ollama, and free cloud models. A model you added without entering a price is counted here too. When a turn's model failed and the agent's fallback answered some of its calls, those calls' tokens and cost count under the fallback's model, in the subsection its provider belongs to and with what that provider billed. The turn itself counts once, under its own model, or under the fallback's when the fallback answered every call. Each provider has a card with its turns and tokens. In the chart view, the bars show tokens, because every cost is $0.00. A **Combined total** row sums all three subsections.

A subscription costs $0.00 per token, so its dollar figures do not show how much you use it. To see how many requests your Ollama Cloud account made, open **Cloud usage** on the Ollama Cloud card in [Settings → LLM Providers](/settings?section=providers).

### Circuit Breakers

The panel has three groups, in order: **LLM providers**, then **MCP servers**, then **Decision providers**. It shows one row per breaker that is not serving. Each row shows the state the breaker is in, why it is there, and how many of its recent calls failed. Open breakers sit above probing ones. A breaker that is serving is not listed here. It shows beside what it guards: on the provider's card in [Settings → LLM Providers](/settings?section=providers), beneath the server on the [MCP Servers](/mcp-servers) page, and on JEV's card in [Settings → Decision Providers](/settings?section=decision-providers). Each name here links to that place. The panel is absent while every breaker is serving. Breakers are created the first time a subsystem is called.

It sits directly above Chat Performance, because that is the blind spot it closes. A breaker that has opened refuses every call in microseconds. So the latency percentiles below it *improve*, and the error rate stays flat, while the work behind them is failing.

| State | What it means |
| --- | --- |
| **CLOSED** | Serving normally. Calls go through, and their outcomes feed the failure-rate window. |
| **OPEN** | Not serving. Every call fails immediately without reaching the provider, until the cooldown (`llm.breaker.wait-seconds`) elapses. |
| **HALF&nbsp;OPEN** | Probing. The next few calls decide whether it closes again or reopens for another cooldown. |

The row says why it is there. An open breaker reads **tripped on** and the rule that tripped it:

- **consecutive failures**: three exhausted calls in a row. This rule fires first on a low-traffic install.
- **failure rate** or **slow call rate**: half of the recent window.
- **probe failed** or **probe slow**: a probe reopened it.

A breaker you isolated reads **isolated by you**. A half-open breaker reads **probing — the next calls decide**. What each subsystem counts as a failure, and the streaming budgets behind a slow call, are described under [LLM Providers](/guide#settings-when-a-provider-misbehaves) and [MCP Servers](/guide#skills-tools-mcp-when-a-server-stops-answering).

Each row here carries **Restore**. **Isolate** asks first. It sits beside the provider or server, on its serving breaker. Isolating is bounded rather than latched. It restarts the ordinary cooldown, so a provider that is actually healthy closes itself again. The provider does not stay dark until you remember it.

Together, these two actions are also the failover drill. Isolate an agent's provider, send it a turn, and watch it land on the fallback provider and model set on that agent. Then restore. This exercises the fallback path end-to-end, on your schedule, and no background job spends tokens to rehearse the same thing forever. An agent with no fallback set answers the drill with a fast, clean failure.

Every state change is written to the event log under the `CIRCUIT_BREAKER` category. When JClaw's own handling of a breaker event fails, that failure is also written there, as a WARN line. A breaker you isolated says so in the log, rather than reporting a failure rate. An operator's decision never reads back as the provider having broken. With OpenTelemetry export on, the same transitions arrive as the `jclaw.breaker.transitions` counter and a `circuit_breaker.transition` span event. Alarm on the transition to `OPEN`, not on the errors underneath it.

With `alerts.delivery` set under [Settings → Alerts](/guide#settings-alerts), JClaw also messages you when a provider or MCP server breaker opens. That message says why it tripped. JClaw messages you again when the breaker recovers, even if JClaw restarted in between. An MCP server that reconnects counts as recovered, also when it connects again after a restart, and the message says it reconnected. Each outage is announced once. A breaker that keeps reopening announces at most once every 15 minutes, even when JClaw restarts during an outage. A breaker you isolate or restore by hand sends nothing. Editing, turning off or deleting an MCP server while it is down also ends its outage without a message. JClaw messages you in the same way when one of its local Python sidecars, or the browser tool's Chromium, fails to start, and again when it next starts. JClaw also messages you when a program or service outside it that a feature you turned on needs, such as ffmpeg, stops working, and again when it works. An alert that cannot be delivered is written to the event log under `OPERATOR_ALERT`.

### Chat Performance

This panel shows latency percentiles per pipeline segment of a turn, not per model. The segments are, top to bottom: **Voice**, **Queue wait**, **Prologue**, **Dispatcher wait**, **Time to first text**, **Stream body**, **Tool execution**, **Persist**, **Terminal delivery**, then **TTFT**, **Tool rounds before text**, **Reasoning before text**, **Memory recall** and any other segment, and **Total**. Filters sit in the panel header: a **7d / 30d / All** window (default 30d), an agent select, and a channel select. Three views are toggled in the panel header:

- **Table**: per-segment latency. Columns: sample count (n), p50 / p90 / p99 / p999 percentiles, and min/max. Child segments are indented under their parent.
- **Distribution chart**: overlapping latency density curves, so you can compare the segments' distributions at a glance.
- **Counts**: the per-turn call and round counts described below.

Use this panel to spot a slow segment or a slow channel before users complain.

The trash icon (**Clear latency metrics**) deletes every recorded latency sample. This includes browser INP rows, all windows, all agents, and all channels, not just the current filter. It asks no confirmation.

The **browser** channel is different. It measures the JClaw web app itself, rather than a chat turn. Each time an interaction in the app (a click, a keypress) becomes the slowest of your session, the page reports its **Interaction to Next Paint (INP)**. Selecting **browser** shows those as one INP row. "All channels" leaves them out, so they never mix into the turn figures. An interaction slower than 200 ms (Google's "good" limit) also lands in [Logs](/logs) under category **browser**. The log names the page and the element, and how the time split between waiting, running handlers, and repainting.

The **Counts** view holds up to six per-turn figures. They are counts, not durations, so they get their own view instead of rows in the latency table. Its columns are Metric / turns / total / p50 / p90 / p99 / max. **total** is the windowed sum, which has no meaning for a duration:

| Row | What it counts |
| --- | --- |
| **LLM calls / turn** | Chat requests dispatched to a provider during the turn. That is the first call, plus every tool-loop continuation, retry-with-nudge, prologue summarization, and any call a tool makes on the turn's behalf. Transport retries behind one dispatch are not separate calls. A failover to a second provider is. |
| **Cache-served calls / turn** | How many of those calls had their prompt served from the provider's cache. This is much cheaper than an uncached call. |
| **Tool rounds / turn** | Tool-execution rounds. A round can carry several tool calls, and it is not a model call. |
| **Tool results checked / turn** | Tool results checked before the model reads them. The check only records a verdict. The model still sees the result unchanged. |
| **Tool results flagged / turn** | How many of those failed the check: blank, an error, or a failure the tool itself reports, such as a non-zero exit code. Only turns with a flagged result contribute. |
| **Memory recalls / turn** | Memory recalls during the turn: the one made while assembling the prompt, plus any the `memory` tool makes. |

Only turns with at least one cache-served call contribute to the Cache-served row. So the cache-served share is printed as a percentage line under the table. It is the ratio of the two rows' totals, not a subtraction of percentiles. Percentiles do not subtract.

Watch **LLM calls / turn** when you change agent configuration. It tells you whether a change bought its quality with extra model calls.

### Chat Compression

This panel shows token savings from [Content Compression](/guide#agents) of large tool results. It has the same **7d / 30d / All** window (default 30d), agent select, and channel select as Chat Performance. The selects list every agent and channel that ran a turn or compressed a result in the window. Five tiles head the panel:

- **Tokens saved**: tokens before minus after, over the window.
- **Reduction**: the saved share, with the before → after totals.
- **CCR hit rate**: how many `ccr_retrieve` calls found the original they asked for. Retrievals carry an agent but no channel, so this tile follows the agent select and ignores the channel select.
- **Inflation guards**: compressions discarded because the result was not fewer tokens than the original, beside the count of compressions kept.
- **First-call cache**: how much of the prompt the provider read from its cache instead of processing it again, counting only the first model call of each turn. The share over all calls is beneath it. A turn can make several calls, for example when it uses tools, and each call can reuse what the call before it cached. Only the first call can reuse what the previous turn left in the cache, so this figure shows how well the cache carries over from one turn to the next. It is measured from the turns in the window, not from compressions, so it shows for an agent that never compresses, and the trash icon does not clear it. Older turns that did not record their first call are left out. A dash (—) means there is nothing to measure yet, and **no turns** means no turn matches the filters.

Below them are **Saved by content type**, **Algorithm usage**, and **Fetch-back rate by tool**. When JClaw compresses a large tool result, the agent can call `ccr_retrieve` to get the full original back. That call is a fetch-back. Fetch-back rate by tool shows, for each tool, how many of its compressed results the agent fetched back: the bar is that share, and the label reads, for example, *9 of 10 · 90%*. A result counts once, however many times it was compressed or fetched back. A tool near the top usually needs its results in full; a tool near the bottom works well compressed. The list follows both the agent and the channel select. Compressions and fetch-backs saved before JClaw recorded their tool and result are left out, so on an older install the list starts empty and fills as agents work. The table and chart icons in the header switch all three between bar charts (the default) and tables. The table columns are *Type / Saved / Reduction*, *Algorithm / Events / Saved*, and *Tool / Compressed / Fetched back / Rate*. Warnings appear at the foot when inflation guards exceed 5% of attempts, when the CCR hit rate falls below 50%, or when a content type keeps under 10% of its tokens while the hit rate is below 90%.

The trash icon (**Reset compression metrics**) deletes every recorded compression event, not just the current window, without confirmation.

Each compression event is kept for 30 days by default, set under **Settings → Logging → Compression Metrics Retention**, which accepts 30 to 3650 days, or `0` to keep every event. The panel's totals stay when older events are deleted, so the **All** window still covers every event.

### Recent Activity

This panel is a live tail of the last 10 events. It shows the same message columns as the [Logs](/logs) page, but **without** the expand chevron. Events cannot be expanded inline here:

| Column | Width | Notes |
| --- | --- | --- |
| **Level** | narrow | Color-coded: red `ERROR`, yellow `WARN`, muted `INFO`. |
| **Category** | medium (narrower on small screens) | The subsystem the event came from. |
| **Agent** | narrow | Owning agent id (or `—` placeholder for none). |
| **Message** | flex | One-line description. |
| **Timestamp** | wide, right-aligned | Local date · time (matches Logs format). |

A segmented toggle in the panel header switches the table between four views:

- **All activity** (default): the event tail described above.
- **Video jobs**: recent video-generation jobs with their state (`PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED`), prompt, submitted time, and a "see in conversation" link to where each was requested. Use it to track `generate_video` jobs as they run, without leaving the dashboard.
- **Scrape jobs**: the 10 most recent [background scrapes](/guide#scrapes) with their state, site, progress, and start time. The site links to the job's page on [Scrapes](/scrapes).
- **Coding runs**: the 10 most recent [coding runs](/guide#subagents-acp-harness) with their status, name, origin, and start time. A run is named by its label, or by its folder when it has no label. A run that failed before it got a folder is listed too, as *Run #ID*, and its log gives the reason. Click the name to open the **Coding run log** panel. See [Watching a coding run](/guide#subagents-coding-run-log) for what each line means. A run started from a chat has a "see in conversation" link. A run started by a task shows *task NAME*.

For full filtering and expansion, click through to the [Logs](/logs) page.

## Logs

The [Logs](/logs) page is the operator's microscope. Every meaningful event is logged with a category, a level, a message, and, for some events, a JSON details blob. These events are agent runs, tool calls, subagent spawns, task fires, channel webhooks, configuration changes, and notifications.

JClaw masks credentials before it writes an event. An agent often puts a key on a command line or in a tool call, for example `curl -H "X-Api-Key: ..."` or `?apikey=...`. The event keeps the name of the header, parameter or variable and shows `[redacted]` in place of the value. The log file `logs/application.log` gets the same masked text. Masking covers key headers, bearer and basic credentials, cookies, keys and tokens in a URL, `user:password` pairs, password options on a command, and common token formats. JClaw recognizes a credential by the name beside it or by its format, so a secret with neither can still appear. It does not change the conversation itself: a command an agent ran is still stored in full in that conversation's history. Older events, written before masking was added, are not masked.

### Filters

Three filters sit across the top:

- **Category**: restricts to one subsystem. The list is built from the categories already present in the event log, so every category that has written an event is selectable. Examples: `llm`, `channel`, `tool`, `CIRCUIT_BREAKER`, `router` (the Auto router's choices and failovers), `jclaw_api` (every call an agent made through that tool), and `OPERATOR_ALERT` (an alert that could not be delivered, or JClaw's note of an outage that it could not save or delete). Per-event categories are grouped: **Subagents** (`SUBAGENT_*`), **Tasks** (`TASK_*`), and **MCP** (`MCP_*`). A group appears once one of its categories has an event. The list reloads each time you focus the filter, so a category first written while the page is open shows up without a reload.
- **Level**: `ERROR`, `WARN`, or `INFO`.
- **Search**: free-text match on the message body.

Filters compound. Clear them by setting Category back to **All categories**, Level back to **All levels**, and emptying the search box.

### Auto-refresh

A checkbox sits in the top-right. It is **on by default** and refreshes every 5 seconds. The interval pauses while the tab is hidden, so you do not burn a backend query when nobody is watching. Untick it when you are investigating a frozen-in-time problem and want a stable view.

### Columns

| Column | Notes |
| --- | --- |
| (chevron / ◦) | A `›` chevron marks rows with structured details. Click to expand inline. Rows without details show a hollow `◦` placeholder. This keeps the column aligned and makes the "no details" state unambiguous. |
| **Level** | Color-coded `ERROR` / `WARN` / `INFO`. |
| **Category** | The subsystem the event came from. |
| **Agent** | Owning agent id (or `—` for none, on system-scoped events). |
| **Message** | One-line description of what happened. |
| **Timestamp** | Full local date and time, formatted the same way as the Dashboard's Recent Activity panel. |

### Expanding an event

Rows with a chevron are clickable. A click expands the details payload inline below the row. The payload is typically JSON: a request or response body, a stack trace, or structured outcome data. It is indented under the message column for alignment. Click again to collapse.

Rows with a hollow circle have no details. This is common for boot-time and lifecycle events, where the message is the whole story.

### Use cases

- **"Why didn't my agent reply?"** → category `agent` and/or `llm`, level `ERROR`.
- **"What did my channel webhook receive?"** → category `channel`.
- **"Did my scheduled task fire?"** → category `task`.
- **"Did a subagent get killed or time out?"** → Subagents optgroup, then pick `SUBAGENT_KILL` / `SUBAGENT_TIMEOUT`.
- **"Why was a tool slow?"** → category `tool`, then search the tool's name.

:::tip Start with ERRORs
When something is broken, set the level filter to `ERROR` first. Most issues surface as a single explanatory error line. The rest is noise until you have a hypothesis.
:::

:::note Privacy
Logs include the metadata of what happened, not the full conversation content. A Telegram message's first 50 characters are logged, and the first 200 of a tool's arguments and response.
:::

:::note Retention
Events older than the configured retention window (default 30 days, set under **Settings → Logging → Event Log Retention**) are swept by `EventLogCleanupJob` at startup and on a daily tick. The Logs page has no export. Copy out what an active investigation needs before the cutoff.
:::

## Sidebar status pip

Besides these two pages, the small colored pip at the bottom of the collapsed sidebar (or the labeled row when expanded) reports the live API status. Red means the backend is unreachable. Most pages fail until it recovers, and a banner at the top of the page lets you re-check on demand. Amber means a newer release is available, and links to **Settings → Maintenance**. A second pip beside it (below it when the sidebar is expanded) reports whether the running Play framework version matches the `.play-version` pin (green = match, amber = drift, hidden in dist installs where the file is absent).

## Where to go next

- [Settings](/guide#settings): change the behavior of whichever subsystem you are investigating.
- [Chat](/guide#chat): reproduce a problem and watch it surface in the [Logs](/logs).
- [Subagents](/guide#subagents): run-level inspection of fan-out workflows.
- [Tasks](/guide#tasks): run-level inspection of scheduled work.