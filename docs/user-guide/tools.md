# Tools

A tool lets an agent do something besides answer, such as read a web page, run a command or print a file. The [Tools](/tools) page lists every tool built into JClaw. You switch tools on and off for each agent.

## Give a tool to an agent {#give-a-tool}

1. Open [Agents](/agents) and click the agent.
2. Find **Tools**.
3. Turn on the switch next to the tool.

To see what a tool can do, open its card on the Tools page and click **Functions**. Tools from outside programs are on [MCP Servers](/guide#mcp-servers) instead.

## Tools every agent starts with {#default-tools}

| Tool | What it does |
|---|---|
| `web_search` | Searches the web. Needs a [search provider](/guide#settings-providers). |
| `web_fetch`, `web_scrape` | Read one web page, or a page and the pages it links to. |
| `scrape_search` | Searches the pages of the agent's [scrapes](/guide#scrapes-search-a-scrape). An agent has it only while one of them is indexed. |
| `filesystem` | Reads and changes text files in the agent's workspace, and in [folders you add](/guide#tools-folders). |
| `documents` | Reads PDF, Word, Excel, PowerPoint and EPUB files. Writes PDF, Word and HTML. |
| `app_install` | Checks and installs [apps](/guide#apps) the agent built. |
| `task_manager` | Creates and manages [tasks](/guide#tasks) and [reminders](/guide#reminders). |
| `message` | Sends a message on Telegram, Slack or WhatsApp. |
| `subagent_spawn`, `subagent_yield`, `conversation_list`, `conversation_history`, `conversation_send` | Start [subagents](/guide#subagents), wait for them, and follow their work. |
| `diarize_audio` | Writes down who said what in a recording. |
| `confirmation_request` | Asks a Yes or No question with buttons, in Telegram only. |
| `checklist` | Keeps a list of steps while the agent works. |
| `datetime` | Tells the time and converts time zones. |
| `ccr_retrieve` | Gets back the full text of a result that JClaw shortened. |
| `jclaw_docs` | Looks things up in this guide. |

## Tools only the Main Agent starts with {#main-agent-tools}

These reach further than one chat. Other agents have them off until you switch them on.

| Tool | What it does |
|---|---|
| `exec` | Runs shell commands on your machine. See [Shell Execution](/guide#settings-security-shell-execution). |
| `browser` | Uses a web browser that JClaw runs. |
| `jclaw_api` | Reads and changes JClaw itself. See [what it lets each agent do](/guide#agents-jclaw-api-permissions). |
| `agent_spawn` | Hands work to [another of your agents](/guide#subagents). |
| `memory` | Searches, adds and removes [memories](/guide#memory). |
| `conversation_search` | Searches the agent's past conversations. |
| `conversation_tag`, `conversation_link` | Tag and link the agent's conversations. |

## Tools you switch on yourself {#tools-off-by-default}

These are off for every agent, the Main Agent included.

| Tool | What it does |
|---|---|
| `generate_image` | [Makes images](/guide#tools-image-generation). |
| `generate_video` | Makes a short video, which takes minutes. Set it up in [Settings](/guide#settings-media) first. |
| `generate_audio` | [Speaks a text aloud](/guide#tools-audio-generation). |
| `printer` | [Prints](/guide#tools-printing). |
| `skill_read` | Reads [skills](/guide#skills) for an agent without `filesystem`. |
| `chrome_control`, `chrome_script`, `chrome_upload` | Work in [your own Chrome](/guide#settings-agents-chrome), signed in as you. |

## When other people message the agent {#other-people}

Anyone who can message an agent can ask it to use its tools. JClaw keeps some of them back:

- **In a chat that other people read**, no agent gets `exec`, `jclaw_api`, `agent_spawn`, `conversation_link` or the Chrome tools.
- **When someone else messages the Main Agent**, it also does not get `filesystem`, `documents`, `printer`, `app_install` or `scrape_search`.

The other tools you gave the agent stay available, some with a smaller reach. For an agent that talks to other people, switch off what it does not need.

Your approval can be needed too. See [Tool Approvals](/guide#settings-security-tool-approvals).

## Let a custom agent work in other folders {#folders}

With `exec` and `filesystem`, a custom agent works only in its workspace. To let it work in a project or a documents folder too, add the folder under **Folders Outside the Workspace** on the agent's page. The list starts empty.

| Access | What the agent can do there |
|---|---|
| **Read** | Read the files |
| **Read and change** | Read, change, add and delete files |

Type the full path, or start it with `~/`, and press **Add**. A folder includes everything in it. Subagents get the same folders.

The agent can use them when you ask, and in tasks you made. When someone else messages the agent, it stays in its workspace.

JClaw refuses these folders, and any folder that holds one of them, such as your home folder:

- JClaw's own folders
- the agents' workspaces
- secret folders, such as `~/.ssh` and `~/.aws`

It also refuses a link. Add the folder that the link leads to.

On Linux, do not add a system folder such as `/tmp` or `/run`. Through it, the agent could reach other programs on your machine.

:::gotcha A changed file can run later
With **Read and change**, an agent can change scripts and programs in the folder. When you run one of those yourself, it runs without the sandbox. Text on a web page or in a file may try to talk the agent into this. Give this access only for folders whose changes you check.
:::

## Print {#printing}

The `printer` tool prints a workspace file or a text on a printer in your network. It prints to the printer the agent names, or to the default in [Settings](/guide#settings) under **Printers**.

:::gotcha You cannot undo a print
Switch this tool on only for agents that need it.
:::

- **No printer found?** Scans often fail over a VPN or in a container. Give the agent the printer's address.
- **A new address** counts as a risky action, so your Tool Approvals setting decides. New means that no scan found it and it is not the default.
- **The agent says it cannot confirm the print.** Some printers only accept the data and never report back. Look at the printer.
- **Double-sided, color or paper size was ignored.** Older ways of printing cannot pass these on. The agent tells you when that happens.

## Make images {#image-generation}

`generate_image` draws a picture from a description and shows it in the reply. It can also change a picture you uploaded.

1. Choose a service under **Image Generation** in [Settings](/guide#settings-media). Cloud services cost money.
2. Switch on `generate_image` for the agent.

The agent also looks at the picture, to check it. So the picture goes to the agent's model if that can see images. If not, it goes to your **Image Captioning** model.

JClaw keeps a copy in the agent's `tool-images` folder until you delete the conversation. To delete it earlier, press **Delete image from workspace** under the picture.

## Make audio clips {#audio-generation}

`generate_audio` speaks a text and adds the clip to the reply. It uses the voice you chose under **Speech** in [Settings](/guide#settings-media). The first clip can take longer.

| Where | What people get |
|---|---|
| **Web chat** | A player in the reply |
| **Telegram** | A voice note |
| **Slack** | An MP3 file |
| **WhatsApp** | Nothing. Only you can play the clip, in [Chat](/chat). |

Telegram and Slack need `ffmpeg` on this machine. Without it, JClaw sends a WAV file.

A clip can hold 5,000 characters by default. In a scheduled task, ask the agent to save the clip as a file, or it is lost.

## Read web pages {#web-pages}

`web_fetch` reads one page. `web_scrape` also follows its links, by default up to 25 pages or 60 seconds in a chat. Ask for what you need:

| Ask for | What you get |
|---|---|
| Nothing special | The text of each page |
| **Certain values**, such as each price | Only those values from every page |
| **The page's own data** | Facts the site publishes for search engines, such as author and date |
| **A saved file** | The full result of a `web_scrape` in the workspace, and a summary in the chat |

For more pages, ask for a scrape in the background. It goes on after the reply, by default up to 500 pages or 60 minutes. When it ends, the agent writes to you, which costs one more model call. Ask for the same address again and the agent reads it afresh, and keeps what it read before. See [Scrapes](/guide#scrapes).

To hide your address from websites, use a proxy. See **Proxy Providers** in [Settings](/guide#settings-providers).

## Use a browser {#browser}

Some pages work only in a real browser. For those, the `browser` tool opens Chromium in the background. The first use downloads it, so that reply takes longer.

This browser is separate from your own. It starts with none of your sign-ins.

To see how a page looks on a phone, ask for a screenshot at a size, such as 390 by 844.

### Jev mode {#jev-mode}

Normally the agent's model decides every click. In Jev mode, a model from TypeSafe AI does that, and the agent only states the goal. To use it, choose **Jev (TypeSafe AI)** under **Browser** in [Settings](/guide#settings-agents), and add a TypeSafe key under **Decision Providers**.

:::gotcha Jev sends pages to TypeSafe AI
At each step it sends the goal, the page's address, its visible content and form values. Use **Playwright** for private pages.
:::

- **Write the steps.** "Type Lisbon in the search, submit it, then tick Free cancellation" works better than "find a stay in Lisbon".
- **Give every value to enter.** A run ends with an error when a value is missing.
- **It cannot sign in.** Jev never sees or fills password fields. It also cannot upload files or use pop-ups.
- **Check the result.** **done** means that Jev thinks the goal is met. Nothing verified it.
- **It stops** after 60 actions, five minutes, or several steps that change nothing. The result then says **blocked**, with the reason.

### What the browser can reach {#browser-network}

When you ask, the `browser` and `web_fetch` tools also open addresses on this machine and on your home network, such as your router's page or an app you are building. This needs no setting.

- **Other people cannot use this.** When someone else messages an agent, both tools refuse these addresses.
- **A public website cannot get in by itself.** Its redirects and scripts are refused. The result names the hosts the browser refused. So a sign-in that goes through a public website cannot return to a page on your machine.
- **A local page opened after a public one gets a fresh browser.** The browser then forgets its sign-ins.
- **The addresses where cloud servers hand out credentials** always stay closed.

:::gotcha A page's text can still steer an agent
Text on a page or in a file may try to talk an agent into opening an address on your network. If that happens while the agent works for you, JClaw sees it as your request. To rule this out for an agent, turn off its `browser` and `web_fetch` tools.
:::

Other tools differ:

- `web_scrape` never opens addresses on this machine or on your home network.
- With a scrape proxy, a website that `web_fetch` or `web_scrape` reads may reach what the proxy's network can reach.
- MCP servers can reach your network. So can shell commands, unless you stop them with **sandbox.network**.

A link that opens in a new tab is not followed. The agent gets its address and can open it itself. Video calls do not connect.

## Ask about JClaw {#jclaw-docs}

`jclaw_docs` lets an agent answer questions from this guide, with links. It works without the internet and changes nothing. It searches for words, not meaning, so use the words you see on screen.
