# Settings: Agents & Automation

This group of the [Settings](/settings) page decides how your agents work. Use it to choose models and set limits.

## Chat

| Setting | Default | What it does |
|---|---|---|
| **maxToolRounds** | 100 | How many rounds of tool calls one reply may use. Then the agent must answer. |
| **maxContextMessages** | 1000 | How many recent messages each request holds. Tool calls and results count too. |
| **Summarize at (% of free context)** | 50 | JClaw summarizes the older part of a chat when the chat fills this share of the model's free space. 0 turns this limit off. |
| **…but no later than (tokens)** | 150000 | JClaw summarizes at this size, if that comes first. 0 turns this limit off. |
| **Summarize instead of dropping messages** | On | When off, the agent does not see older messages past **maxContextMessages**. |
| **Side answers kept per chat** | 20 | How many [`/btw`](/guide#slash-commands) answers a chat keeps, from 1 to 50. |

Each summary is an extra model call. To use a cheaper model for it, set **Compaction model** on the agent's [page](/agents). If a summary fails, your messages stay as they are, and [Logs](/logs) shows a warning.

## Model Router

`router/auto` is a model that picks a model. For each message, it chooses a kind of work and then a model from your list for that kind. The chat shows which model answered.

1. Under **Chat**, open **Add a model…** and pick one. `router/auto` then appears wherever you choose a model.
2. Add models to the other lists if you want. An empty list uses the **Chat** list.
3. Put each list in order with the arrows. The first usable model wins.

The other lists are **Summarize**, **Agent work**, **Reasoning** and **Coding**. Each has a tip.

**Prefer subscription and self-hosted models** is on by default. These models then go first, whatever the order. A per-token model beside them shows **fallback only**.

### Choose the classifier

The classifier decides what kind of work a message is. Keyword rules are free, but they read words, not meaning. Any other choice adds one call per message and reads its first 4,000 characters.

| **classifier model** | Where your message goes |
|---|---|
| **Keyword rules (no model call)** (default) | Nowhere |
| One of your LLM providers' models | That provider |
| **JEV (TypeSafe AI)** | TypeSafe AI, which may record or keep it |
| **Baseten** | [Baseten](/guide#settings-providers-baseten-data) |
| **Ollama** | Your Ollama server, and ollama.com for a [cloud model](/guide#settings-providers-ollama-cloud) |
| **Laya** | Your Laya server. Read [its limits](/guide#settings-providers-laya-limits) first. |

If the classifier fails or passes the **classifier timeout** (8 seconds), the keyword rules decide. After three failures in a row, a yellow banner says why. Fix the provider or choose another classifier.

### Budget guard

These two limits work only with usage that Ollama Cloud reports.

| Setting | Default | What happens past it |
|---|---|---|
| **Downshift at** | 75% | The four lists other than **Chat** skip that provider and can use the **Chat** list instead. |
| **Exhausted at** | 95% | The router uses that provider only when no other listed model can answer. |

The router also skips any provider that answers "out of credit" for a while.

## Subagents

| Setting | Default | What it does |
|---|---|---|
| **maxDepth** | 1 | How deep [subagents](/guide#subagents) can start subagents. With 1, a subagent cannot start its own. |
| **maxChildrenPerParent** | 5 | How many subagents and hand-offs one agent can run at once. |
| **maxHandOffs** | 10 | How many hand-offs to other agents one turn can start, along the whole chain. |
| **defaultRunTimeoutSeconds** | 300 | How long a subagent can do nothing before JClaw stops it, unless the agent sets a time. |
| **defaultYieldTimeoutSeconds** | 300 | How long an agent waits for a subagent, unless it sets a time. 0 waits until the end. |
| **wakeOnCompletion** | Off | When on, an agent replies when any background run ends, even one it did not wait for. |
| **model** | **Conversation default** | The model that subagents use. A cheaper one saves money on large jobs. |

Past one of the first three limits, JClaw refuses the new run, and [Logs](/logs) shows `SUBAGENT_LIMIT_EXCEEDED`.

## Coding

An agent can hand work to a coding program on this machine, such as Claude Code or Codex. See [Coding runs](/guide#coding-runs).

1. Click your program in the **detected** row. If it is missing, type its command and press **Add** first.
2. For any agent but the Main Agent, switch on **ACP External Harness** on the agent's page.

| Setting | Default | What it does |
|---|---|---|
| **acp.command** | **(disabled)** | The command to run. While it is empty, JClaw refuses every coding run. |
| **acp.model** | The program's own | The model to use. Not every program can: see [Coding runs](/guide#coding-runs-settings). |
| **acp.appEffort** | **medium** | How hard it thinks when it builds [apps](/guide#apps). |
| **acp.workdir** | The agent's workspace | The folder for the runs. Use a full path, or start with `~/`. |

:::gotcha Claude Code does not ask first
JClaw starts Claude Code in a mode that asks nobody before an action. With **acp.sandbox** on **Off**, the default, a run reaches everything your account can, except JClaw's secret folders. With **Every run**, it writes only in its own folder. See [the sandbox](/guide#coding-runs-sandbox).
:::

A run can take 30 minutes. `subagent.maxWallClockSeconds` changes that, through the [config API](/guide#settings-security-source-only-controls).

## Software Factory

The factory builds Jira stories and GitHub issues labelled `afk`, with nobody watching. It leaves each one on a local branch for your review. It runs only on a Mac.

1. Fix each prerequisite marked **missing**.
2. Enter a Claude OAuth token or Anthropic API key, and your Jira URL and token. Press **Save**.
3. Press **Run installer**.

| Control | What it does |
|---|---|
| **Harness**: **Stop** | Stops the factory. Running stories fail. |
| **Gateway**: **Pause** | Starts no new story. Running stories fail. |
| **Run installer** | Restarts the factory. A running story keeps its branch and resumes later. |

Select a story to read its logs. The arrow at the end of its row opens the ticket in Jira or GitHub.

When the factory serves several repositories, each story shows the one it belongs to, and **Repository**, above the list, shows only the stories of the one you pick. **Setup** lists the repositories. One marked **refused** builds nothing until you fix the reason shown beside it.

A story labelled `afk-merge` goes into your local `main` without your review. The factory never pushes `main`.

## Web Scraping

These limits apply when an agent reads many pages of a site. It can ask for fewer pages, never more.

| Setting | Default | What it does |
|---|---|---|
| **max-pages** | 25 | Pages that one call reads. |
| **max-depth** | 2 | How many links deep a call goes. 0 reads only the first page. |
| **respect-robots** | On | Follows each site's `robots.txt`. A call can skip it when you ask. |
| **job.max-pages** | 500 | Pages in one background scrape. |
| **job.max-minutes** | 60 | How long one background scrape runs. It keeps the pages it has read. |
| **impersonate.enabled**, **stealth.enabled** | On | Tries a blocked page again as a real browser would. |

The page and time limits for background scrapes do not apply to [scrapes](/guide#scrapes) you start yourself.

## Browser

| **Browser engine**, for every agent | How it works |
|---|---|
| **Playwright** (default) | The agent's own model reads the page and decides each step. |
| **Jev (TypeSafe AI)** | TypeSafe AI's model decides each step. Without a TypeSafe API key in [Decision Providers](/settings?section=decision-providers), agents keep using Playwright. |

:::gotcha Jev sends each page to TypeSafe AI
At every step it sends the goal, the page's address, title and visible text, form values, and what the agent typed. Hidden password fields stay out. TypeSafe AI may record it. Use Playwright for private pages.
:::

### Browser components

The `browser` tool needs a driver and Chromium, about 300 MB together. They download when an agent first uses the browser, and that reply waits a few minutes. To avoid the wait, press **Download now**.

## Chrome

An agent can work in your own Chrome, signed in as you. It works only in a tab group named **JClaw**. Your other tabs stay private, unless you drag one in.

:::gotcha A page can trick an agent
The agent can use your saved logins, and text on a page can give it false instructions. Keep each site list short. The list protects you better than approvals do.
:::

### Connect Chrome

Chrome must run on the same computer as JClaw.

1. In Chrome, open `chrome://extensions` and turn on **Developer mode**.
2. Press **Load unpacked** and choose the `chrome-extension` folder of your JClaw install.
3. In JClaw, press **Pair extension** and copy the token. JClaw shows it once.
4. Click the extension's icon, paste the token, and press **Save and connect**. Change **Port** first if JClaw does not use 9000.
5. On the agent's [page](/agents), turn on the `chrome_control` tool. File uploads and scripts are separate tools.
6. List the sites that agent may open.

The tool works only in chats that you alone read, and in tasks you made there.

### Choose the sites {#chrome-sites}

Under **Sites each agent may open**, write one site per line and press **Save**.

| Line | What it allows |
|---|---|
| `example.com` | That site only, not `www.example.com` |
| `*.example.com` | Its subdomains, not `example.com` itself |
| Nothing | No site |

JClaw checks the address again before each action. If a page leads to a site that is not listed, the agent cannot read it or act on it.

Addresses on your computer and your private network are always blocked, JClaw included. Only you can change these lists.

### What needs your approval {#chrome-approvals}

| Action | Needs approval |
|---|---|
| Open a listed site, read, scroll, take a screenshot | No |
| Follow a plain link to another page | No, even if the link signs you out or confirms something |
| Type, choose an option, tick a box | No, and some pages save this at once |
| Click anything else, press a key, drag | Yes |
| Attach a file with `chrome_upload` | Yes. Only files in the agent's workspace, up to 25 MB. |
| Run a script with `chrome_script` | Yes. Main Agent only, and off until you allow it. |

JClaw **refuses** an action that needs approval unless [Tool Approvals](/guide#settings-security-tool-approvals) is **Ask**. It then asks in the agent's Telegram chat with you. With no Telegram chat connected, it refuses.

If you answer **✓ Always**, that agent uses that tool without asking again, for every later click or script. To undo it, open **Standing Tool Approvals** on the agent's page. **✓ Session** lasts until JClaw restarts.

### Main agent only {#chrome-main-agent}

| Option | What it allows |
|---|---|
| **Allow any site** | Skips the site list. Your computer and private network stay blocked. |
| **Click without asking** | Clicks, key presses, drags and file uploads run without approval. |
| **Run page script** | Lets the agent ask to run scripts. A script can read what the page keeps and act as you. |

### What is sent to models {#chrome-data}

Page text and screenshots go to the agent's model. If that model cannot read pictures, your [Image Captioning](/guide#settings-media) model gets the screenshot, unless the agent's captions are off.

If you choose a **find model**, it gets the labels of the page's links, buttons and fields.

### Stop an agent in Chrome {#stop-chrome}

- **Stop everything now:** turn off **JClaw Bridge** in `chrome://extensions`.
- **Stop one agent:** empty its site list and press **Save**. For the Main Agent, also turn off **Allow any site**.
- **End the pairing:** press **Unpair**. This cancels the token and disconnects the browser at once.

## Tasks

| Setting | Default | What it does |
|---|---|---|
| **retentionDays** | 30 | Days until JClaw deletes a finished, failed or canceled [task](/guide#tasks) and its history. 0 keeps them. |
| **defaultTimezone** | Your [timezone](/guide#settings) | The timezone for scheduled tasks that do not set their own. |
| **fireIdleSeconds** | 600 | Cancels a run that does nothing for this long. |
| **fireMaxDurationSeconds** | 1800 | Cancels a run that takes longer than this. |
| **pauseAfterFailedOccurrences** | 0 | Pauses a recurring task after this many failed runs in a row, and alerts you. |

In the last three, 0 turns the limit off.

## Skills Promotion

When you promote a [skill](/guide#skills), a model replaces secrets and personal data in its text files with placeholders such as `[API_KEY]`. **provider** and **model** choose that model. The default is the Main Agent's.

Binary files and license files are published unchanged, so check those yourself.
