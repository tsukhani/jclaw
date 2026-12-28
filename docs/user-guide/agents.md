# Agents

Chat works because an agent sits on the other end. The [Agents](/agents) page is where you configure those agents. There you set the model, the system prompt, the tools, the attached skills, and the MCP servers the agent can call.

Every agent appears in the **Agent** dropdown on [Chat](/chat). Once an agent is **enabled**, you can also bind it to external channels on [Channels](/channels).

## Main Agent vs custom agents

The page splits into two sections:

- **Main Agent**: the built-in singleton. It is always enabled. You cannot rename it or delete it. It is the agent [Chat](/chat) opens on. External [channels](/channels) reach it only through a binding, the same as any other agent. It ignores groups: its bot can be added to one, but on Telegram, Slack and WhatsApp it answers only your own direct messages, plus on Slack your replies under the posts JClaw delivers, and on WhatsApp it uses only WhatsApp-Web (see [Who a bot answers](/guide#conversations-and-channels-who-a-bot-answers)). Use a custom agent for a group.
- **Custom Agents**: every agent you create yourself. You can enable, disable, edit, or delete these freely. **Delete All** in the section header removes every custom agent at once. It asks for a typed confirmation first, and it leaves the Main Agent alone. Deleting an agent also deletes its workspace folder with the files in it. If you made that workspace a link to another folder, JClaw removes only the link: the folder it leads to stays, with everything in it.

Both kinds use the same configuration surface, with three differences. You cannot change the Main Agent's **Name**. The Main Agent also gets a couple of extra shell privilege controls that custom agents do not need (see "Shell Exec Privileges" below). Only custom agents have **ACP External Harness**.

## What jclaw_api lets each agent do {#jclaw-api-permissions}

`jclaw_api` lets an agent use JClaw's own API: read its chats and tasks, change settings, and more. What a call may do depends on who makes it. In the table, *its own* means what belongs to that agent, and *every agent's* means the Main Agent reaches all agents' rows.

The table covers `jclaw_api` only. An agent also works through its other tools. For example, an agent that has the file tools and the **skill-creator** skill writes a new skill into its own workspace, and an agent that has the `memory` tool keeps its own memories with it.

| What | You | Main Agent | Custom agent with `jclaw_api` |
| --- | --- | --- | --- |
| Read, rename, star, pin, tag or link conversations | All | Every agent's | Its own |
| Change a conversation's model or thinking level | Yes | Yes | No |
| Delete a conversation or a message, stop a running reply, or send a chat message through the API | Yes | No | No |
| Run now, pause, resume, reorder, steer or cancel the messages waiting in a conversation's Queue | Yes | No | No |
| Create, change, run, pause or delete tasks, and read their runs | All | Every agent's | Its own, without choosing the model |
| Mark a task as trusted, or clear the task run history | Yes | No | No |
| Subagent runs, scrape jobs and background programs: read, stop or delete | All | Every agent's | Its own |
| Notifications, video jobs, and cost and latency figures | All | Every agent's | Its own |
| Read an agent's settings, tools and skills | All | Every agent's | Its own |
| Create an agent, or change an agent's model, prompt or other settings | Yes | Yes | No, not even its own |
| Delete an agent, switch its tools or skills on or off, give it `jclaw_api`, or manage its workspace files, skill secrets and approvals | Yes | No | No |
| List and read saved prompts | Yes | Yes | Yes |
| Create, change, delete, generate or export prompts | Yes | Yes | No |
| Import prompts | Yes | No | No |
| Read skills, tools, slash commands, prompt categories, time zones, hosted apps, JClaw's status, and speech, image, video, OCR and printer status | Yes | Yes | Yes |
| Add a skill to **Global Skills** (from a catalog, a zip or an agent's workspace), rename or delete one, or install one on an agent | Yes | No | No |
| MCP servers: read, add, change, remove or test | Yes | Yes | No |
| Read the configuration, providers and model router; create, rename or delete a provider; add, change or remove a provider's model, set the router's lists, refresh prices | Yes | Yes | No |
| Set the model that captions images, labels speakers, finds page elements in Chrome, cleans a skill you promote, or runs subagents and coding agents, and the multipliers of JClaw's token estimates | Yes | Yes | No |
| Change any other configuration key, or a log level | Yes | No | No |
| See which channel kinds are active | Yes | Yes | Yes |
| Read the channel setup | Yes | Channel settings and WhatsApp links | Its own WhatsApp links |
| Add, change or remove a Telegram, Slack or WhatsApp link | Yes | No | No |
| Read metrics, circuit breakers, and the restart, upgrade and Java status | Yes | Yes | No |
| Restart JClaw, from a conversation (never from a scheduled task) | Yes | Yes | No |
| Upgrade, back up, restore, repair or compact | Yes | No | No |
| Memory, logs, sign-in and password, Tailscale Funnel and WireGuard, Chrome, telemetry and the software factory | Yes | No | No |

- A custom agent without the switch has none of this. Only you switch `jclaw_api` on, under **Tools** on the agent's page.
- A subagent never has `jclaw_api`, whatever the agent that started it has, and neither does the eval agent.
- An agent is offered `jclaw_api` only in a chat whose replies only you read, such as the web chat.
- A custom agent's task delivers into a web chat only if that agent can reach the chat, unless you or the Main Agent set the delivery.
- Every change made through `jclaw_api` still goes through your setting under **Settings → Tool Approvals**.

## Creating or editing an agent

Click **New Agent** at the top of the page, or click an existing agent's name to edit it. The edit view groups configuration into sections, scrollable on one long page.

### Basics

| Field | What it controls |
|----------------------|-----------------------------------------------------------------------------------------------------------------|
| **Name** | How the agent appears in the Chat Agent dropdown and breadcrumbs. |
| **Description** | A short blurb shown under the name. Optional, but useful when you have many agents. |
| **Agent type** | **Personal** or **Service**. A personal agent works for one person. A service agent works for whoever is talking to it, such as the members of a shared channel. The difference is two workspace files (see "Workspace file contents" below). Changing the type later changes them: a change to **Service** deletes them, after a confirmation; a change to **Personal** adds blank ones. |
| **Default Provider** | The model provider to use. You must configure it first in [Settings → LLM Providers](/guide#settings). |
| **Default Model** | The specific model id within that provider. Type in its list to narrow it, as in every model list (see [Settings](/guide#settings)). The capability pills (thinking / vision / audio / video / no tools) update to show what that model supports. Once the [Model Router](/guide#settings-model-router) lists a model for its Chat class, provider **router** with model **Auto (best value)** is offered too, and picks a model per prompt. |
| **Fallback Provider** | Optional. When the default provider's circuit breaker refuses a turn, or the default provider is no longer configured, the turn goes here. Pick any configured provider other than the default. Leave it at **None**, and such a turn fails instead. See [When a provider misbehaves](/guide#settings-when-a-provider-misbehaves). |
| **Fallback Model** | The model to use on the fallback provider. You choose it. It is not the default model's id, because the fallback need not offer the same models. Set it together with the provider. |

The Main Agent can change these settings for you, for any agent including itself. Ask it in your own chat, for example to switch an agent to another model. Each change is a write through its `jclaw_api` tool, which the Tool Approvals setting decides: under the default, `allow`, it runs straight away on your own turns. It switches an agent only to a model registered under LLM Providers, because saving any other model would switch the agent off, and it can add the model to the provider first. The Main Agent is also the only agent that can create an agent, create or rename an LLM provider or add an MCP server. A provider it creates gets its own card in Settings → LLM Providers; it cannot change a provider that already exists. No other agent can change any agent's settings, not even its own, and it can see only its own. The same holds for how JClaw itself is set up. Only the Main Agent can read the settings, the LLM providers, the MCP servers and the channel configurations through the API, or see what the other agents cost. Any other agent sees only its own notifications, video jobs and cost figures. The agent type and access to coding harnesses stay yours to change.

### System prompt

There is no free-form prompt field. The platform assembles what the model sees before every turn from this agent's workspace files (see "Workspace file contents" below), its skills, its core memories, and the platform's own standing context. Set the agent's voice, role, constraints, and any context that does not change between conversations in those files. `AGENT.md` and `SOUL.md` are the usual places.

You can preview exactly what the agent will receive, including any standing context the platform adds from workspace files and skills. Click **Inspect prompt** at the top of the edit form. The breakdown shows each section with character and token counts.

### Tools

Every tool available to the agent appears here, grouped by category: **System**, **Files**, **Web**, **Utilities**. Each tool has its own toggle. Under the tool's name, a pill shows how many functions it has. Click the pill to read what the tool does and what each function is for, and click it again to close it. A master toggle in the section header enables or disables all of them at once. Tools are first-party capabilities (web fetch, file system, code execution, search, and others). Tools from [MCP Servers](/mcp-servers) are not listed here. Switch a server on in the **MCP Servers** section below.

A new agent starts with most tools on. A few are off until you switch them on: the shell (`exec`), `agent_spawn`, `jclaw_api`, `memory`, `conversation_search`, `conversation_tag`, `conversation_link`, `browser`, `skill_read`, printing, the Chrome tools, and image, video and audio generation. The Main Agent has the first eight on by default. A subagent's helper copy gets the shell only when the agent that started it has the shell. It never gets `agent_spawn` or `jclaw_api`. In a chat that other people read, such as a guest's Telegram or WhatsApp chat or a group, an agent is not offered the shell, `agent_spawn`, `jclaw_api` or the Chrome tools.

`conversation_tag` lets an agent add, remove and read the tags on its conversations. `conversation_link` lets it link related conversations, list a conversation's links, and find conversations by name. Both reach only the agent's own conversations: a helper copy's chat takes no tags or links. This holds for the Main Agent too: neither tool tags, links or finds another agent's conversations. In a chat that other people read, such as a guest's Telegram chat or a group, an agent is not offered `conversation_link`, and `conversation_tag` reaches only the conversation of that chat.

`conversation_search` lets an agent search its own conversations and those of the helper copies it started. In a chat that other people read, it searches only the conversation of that chat.

`conversation_list` lists the subagent runs an agent started, and `conversation_send` sends a message to one that is still running. In a chat that other people read, both reach only the runs started from that chat.

`jclaw_api` lets an agent call JClaw's own API. Only you can switch it on: no agent can switch it on for itself or for another agent. Among the MCP servers, an agent other than the Main Agent sees only the ones you switched on for it. What the tool lets each agent do is in [What jclaw_api lets each agent do](/guide#agents-jclaw-api-permissions).

Tools that need extra setup (an API key, a workspace path, a shell allowlist entry) are configured under the matching [Settings](/guide#settings) section.

See [Skills, Tools & MCP Servers](/guide#skills-tools-mcp) for the full catalog.

### Skills

Skills are reusable instruction bundles you published on the [Skills](/skills) page. Attaching a skill to an agent lists its name and description in the agent's system prompt. The agent reads the skill itself when a task calls for it. To read it, the agent needs the `filesystem` tool. If you keep `filesystem` off for this agent, turn on `skill_read` instead, which reads a skill and nothing else. With neither tool, the agent works from the skill descriptions alone. See [Reading skills](/guide#skills-tools-mcp-reading-skills). Use skills for capabilities you want to reuse across multiple agents: a coding style guide, a research methodology, an output format, a persona.

Skills can also contribute to the agent's effective shell allowlist (see "Shell Allowlist" below).

### MCP Servers

Servers you connected on [MCP Servers](/mcp-servers) get their own **MCP Servers** sub-section below Tools. It appears once the agent has been saved and at least one server is connected. It shows one row per server. The row has a single server-level toggle and a chevron. The chevron expands a read-only list of the actions the server exposes. There is no per-action toggling. The agent gets the whole server or nothing.

### Workspace file contents

The platform reads a small workspace of named markdown files into every turn's system prompt. There are five canonical files, switchable via the tab strip:

| File | Conventional use |
|-----------------|----------------------------------------------------------------------------------------|
| `SOUL.md` | Long-running identity and values material: the "who is this agent" bedrock. |
| `IDENTITY.md` | Self-description, voice, mannerisms. |
| `USER.md` | What the agent knows about you, the operator. Its `Name:` line is how the agent and its memories refer to you. |
| `BOOTSTRAP.md` | First-run scaffolding the agent re-reads at the start of every fresh conversation. Until `USER.md` has your name, it asks for it once, in a direct chat. |
| `AGENT.md` | Project, repo, and workspace notes you want the agent to carry into every turn. |

On the Main Agent, a guest's turn reads neither `USER.md` nor `BOOTSTRAP.md`, because both are about you. A guest is anyone other than you, such as a visitor to a hosted app that uses the Main Agent. The same goes for a subagent the Main Agent starts on a guest's turn, and for a run of one of its tasks that fires without `jclaw_api`, such as a task a guest set up (see [Tasks](/guide#tasks-tips-and-gotchas)). Such a turn cannot open, write, print or install any file in the Main Agent's workspace either: it is not offered the file, documents, printer or app-install tools, so it cannot read `USER.md` any other way.

A **Service** agent has no `USER.md` or `BOOTSTRAP.md`. Its tab strip shows only the other three. Nothing tells it who it works for, it is not prompted to ask anyone's name, and a name someone gives it is never recorded as its owner's. Changing a personal agent to Service deletes the two files but keeps the memories it already holds. Review them on [Memories](/memories) if they should not carry over. A service agent also takes no side questions (`/btw`) or side conversations (`/side`), since there is no owner to ask them (see [Slash commands](/guide#chat-slash-commands)). Side questions and side conversations it had before it was changed to Service can still be read, but not added to. Its subagents are not service agents, so they keep both.

The platform reads these files on every turn when the system prompt is assembled. A 30-second cache holds them, and saving invalidates it at the moment you save. So an edit takes effect on the agent's next turn, without a conversation reset or a restart.

The agent can change these files itself, so the prompt carries only a version you approved. What you save here is approved. A change the agent makes takes effect at once only when all of these are true: it came from your own chat (the web chat, or your own direct messages), that conversation has read nothing from outside (no web pages, search results, command output, files people sent, messages from other people, messages another agent or a task posted in the chat, a `/subagent info` or `/subagent history` reply, a `/prompt` reply that shows your saved prompts, most [alerts](/guide#settings-alerts), or memories of what other people said), and the change passes the prompt-injection check. Replying in the web chat to a reminder (**Reply in chat** on its toast) or to a message delivered to the chat counts as reading it, and so does replying on Slack or WhatsApp to a task's result or to a message another agent sent. A web chat reply quoting a message taken from another conversation counts too, as does one quoting a message in a new chat before its first message is answered, such as that first message or a `/help` answer, or one whose **Reply** you clicked while another conversation was still opening or after it failed to open. So does any reply with a quote sent from a browser tab opened before you upgraded JClaw, until you reload it. On Telegram, replying to or quoting any message counts as reading it, except one of your own in the same chat and one of the bot's replies in that conversation. The bot's other messages count, such as a task's result, a message another agent sent, a reminder or an alert, and so does a reply from before you typed `/new`. Telegram does not say where the bot's message came from, so JClaw goes by the messages it recorded sending, and a bot message it has no record of counts too. So does forwarding the bot a message someone else wrote. Any other change waits for you. Until you decide, the agent keeps the approved version, with one line in its prompt saying a change is waiting, and [Alerts](/guide#settings-alerts) tell you about it. A change made outside JClaw, such as in a text editor or by copying files back from a backup, waits in the same way.

Waiting changes show above the editor, for example "SOUL.md has changes that wait for your approval. Until then the agent keeps the approved version." The file's tab has an amber dot. Click **Show changes** to see the lines that changed, then **Approve** or **Reject**. **Reject** writes the approved version back. A change the agent made that took effect on its own shows as "The agent changed USER.md, and the change applied on its own." with an **Undo** button, which puts back the version before it. Your name in `USER.md` is recorded by JClaw itself when you tell the agent, so it never waits.

JClaw also checks these files for prompt injection each time you open the agent. If one matches, a panel above the editor lists each match with its file, line and rule, and a tip on how to reword it: "Check each match before you approve a change. Reword approved text that was not meant as an instruction." The tab of a file with a match shows how many it has. The matched text is marked in red in both the editor and the preview, and a hidden character shows as a thin red bar where it sits. Click a match to open its file with the text selected. **Remove hidden characters** deletes the hidden characters from the open file; save the file to keep the change. When you save a file, the files are checked again. To check them again at any time, click **Check files**. If every file is clean, it says "No prompt-injection matches in these files."

### Workspace manager

Below the editor, once the agent has been saved, the **Workspace** panel lists everything on disk under this agent's workspace. That includes whatever the agent has written, not only the five files above:

- **Tree, sizes and dates**: folders expand in place, and a folder's entries load when you open it, with a spinner beside its name until they arrive. Every row shows when it last changed (**Modified**) and its **Size**. A folder's size is everything under it, and its date is the newest change anywhere under it. JClaw keeps those counts, so they usually come with the rows. The first time it counts a folder, for example after a restart, it reads everything under it, so on a large workspace the rows show first, with **…** for each folder's size and date and for the **Total**, and the header says **Counting sizes…** until they arrive. On a narrow screen the **Modified** column is hidden. The header shows the workspace **Total**. Folders, text files, and other files each get their own color and icon.
- **Sort**: click **Name**, **Modified** or **Size** above the tree to sort by that column, and click it again to reverse the order. The first click sorts names A to Z, dates newest first, and sizes largest first. Sorting orders the entries inside each folder, and folders always stay above files. The tree starts sorted by name.
- **Filter**: the filter bar searches the whole workspace, opened folders or not, for the entries whose name contains what you type, and shows each under the folders that lead to it, opened. Until the result arrives, the tree says **Searching…**. A search shows its first 1,000 matches and says how many there are in all. A very large folder shows its first 1,000 rows.
- **Auto-refresh**: the tree reloads every 10 seconds while the tab is visible, so a file a running agent writes shows up on its own. Folder sizes and dates and the **Total** are read again once a minute, and JClaw counts a folder again once its count is a minute old, so a change can take up to about two minutes to show in them. A delete made here shows at once. A new folder shows **…** until it is counted. With a filter typed, the search runs again once a minute instead. It waits while the pointer or keyboard focus is in the list, so a row never moves just as you click it, and reloads as soon as you move away.
- **Download**: a file downloads as itself; a folder downloads as a zip.
- **Back up**: in the panel header, downloads the whole workspace as one zip, Standing Orders included.
- **Delete**: the trash icon asks for an inline **Confirm**. A folder goes with everything in it. A symlink is removed without touching what it points to. The five files above are the Standing Orders. They are marked **protected** and cannot be deleted. Edit them in the tabs instead.
- **Delete several**: **Select** in the panel header puts a checkbox on every row except the Standing Orders. **Select all** ticks every row shown. With a filter typed, it becomes **Select all matching** and ticks only the entries whose own name matches, not the folders shown only because they lead to a match. Ticking a folder ticks everything in it. A box above the tree lists every ticked entry, and marks as **hidden** any that the filter or a collapsed folder keeps out of the tree. The **×** on a line unticks it. **Delete** with the count asks once, naming the entries, then deletes them one at a time. While it runs, a line shows "Deleting 3 of 16" with the entry in progress, and the box lists each entry as **deleted**, **deleting…** or **waiting**. Each entry leaves the tree as soon as it is gone. When it ends, the line says what was deleted, for example "Deleted 16 files.", until you click **Dismiss**. If an entry cannot be deleted, the run stops there: that entry shows **failed** with the reason above the tree, the rest show **not deleted** and stay ticked, so you can try again. **Cancel** leaves without deleting anything.

If you made the workspace a link to another folder, JClaw opens its files only where the agent may work. It opens none of them when the link leads to a folder JClaw keeps from the agent, to another agent's workspace, to a folder that holds either, out of the agents' workspaces folder, or nowhere. The file editor, **Skills** and this panel then show the link, where it leads and what to change. The agent still answers, with the approved text of its five files and without its skills, and its file tools tell it the same reason. Replace the link with a real folder, and the files open again. A link to an ordinary folder in the workspaces folder works, as long as only one agent uses that folder. While the **sandbox** control in [Settings → Security → Shell Execution](/guide#settings-shell-execution) is *Off*, the Main Agent's workspace may also be a link to another agent's. With any other setting JClaw refuses that, for you as well as for a guest.

### Other sections

Six more sections sit on the same page, one line each:

- **ACP External Harness** (custom agents only): sets `acpAllowed`, letting this agent spawn [`runtime=acp` subagents](/guide#subagents-acp-harness) under an external coding harness, outside JClaw's tool and workspace confinement.
- **Memory Autocapture**: automatically capture durable facts from this agent's conversations into long-term memory.
- **Compaction model**: the model that writes the summaries of this agent's older messages when a chat gets long. It starts as the agent's own model. Pick another provider and model, for example a faster or cheaper one, and the choice saves at once; **Use the agent's model** goes back. This agent's older messages are sent to the model you pick, so choose one you trust with them. If that model fails or is removed, the agent's own model writes the summary instead. Pick the router entry to have the router's summary models write it. It also applies to `/compact`, and it writes the topic headings of a long chat's outline.
- **Core memories**: the memories always loaded into this agent's prompt, independent of autocapture, with a cap and a **Migrate excess** action that refiles anything over it.
- **Content Compression**: shrink large tool output (JSON arrays, code, prose) after the model has read it once: a master toggle, per-type sub-toggles, and an aggressiveness slider. A result of up to 6,000 tokens reaches the model whole the first time, and a larger one is shortened from the start.
- **Standing Tool Approvals**: the tools this agent may run without being asked, each granted by an "always allow" tap, with **Revoke** on every row. An "approve for the session" tap is not listed: it ends when JClaw restarts, and revoking the tool from the API clears it at once. A grant counts only on a turn you started: your web chat, or a channel turn the binding proved is yours. A guest's turn in a group chat still goes through the approval prompt or the off-channel policy.

:::note Tool Approvals
Whether a dangerous action (such as `exec`) runs at all when nobody can be asked is decided platform-wide under [Settings → Security → Tool Approvals](/guide#settings) (`tool.approval.offChannelPolicy`: `allow`, `deny`, or `ask`). The two per-agent toggles below only widen what the Main Agent's shell may reach.
:::

### Shell Exec Privileges (Main Agent only)

Two toggles govern how strictly the Main Agent's shell tools enforce safety. Custom agents do not see this section. They inherit the standard policy, and their shell commands always run in the OS sandbox and cannot read the home folder outside their workspace. A subagent copy of an agent follows the agent it was copied from.

| Setting | Default | Effect |
|------------------------|---------|--------------------------------------------------------------------------------------------|
| **Bypass allowlist** | off | When on, the Main Agent can run any shell command, not just the operator-curated allowlist. |
| **Allow global paths** | off | When on, the Main Agent's commands and its file tool can reach outside its workspace directory. JClaw's own data, certificate and log folders stay closed, and JClaw's program files can be read but not changed. |

:::gotcha
**Bypass allowlist** removes the safety floor. Enable it only on a Main Agent you trust, on a machine where you are comfortable letting the model run arbitrary commands. The system-wide allowlist itself is edited in [Settings → Shell Execution](/guide#settings).
:::

Neither toggle loosens the OS sandbox. With `shell.sandbox` set by the **sandbox** control in [Settings → Security → Shell Execution](/guide#settings-shell-execution), a confined `exec` run of the Main Agent can write only inside its workspace, whatever these privileges say. That control governs only the Main Agent; custom agents' commands are confined whatever it says, and are refused on a host that cannot start a sandbox.

### Shell Allowlist (effective view)

This is a derived, read-only view of every shell command this agent can actually run. It expands inline on the edit page. It aggregates:

- The **global** allowlist, edited in [Settings → Shell Execution](/guide#settings).
- Per-skill grants: each enabled skill can contribute commands at install time. The view groups grants by the skill that contributed them.

To remove a per-skill grant, disable or remove the skill. To change the global allowlist, edit [Settings](/settings).

## Enabling and disabling

Each Custom Agent has a toggle on its row. Disabled agents:

- Cannot be picked as a new [channel binding](/channels) target. Existing bindings keep working until you remove them.
- Still exist. Toggle back on to restore.

The Main Agent cannot be disabled.

## Capability pills

Each agent row shows a strip of capability pills derived from the chosen model. Apart from **vision**, **captions**, **audio**, **transcription**, **video** and **interpretation**, a pill only appears when the model supports it:

- **thinking**: the model surfaces its internal thought process.
- **vision**: the model accepts image inputs natively.
- **captions**: whether pictures the model is not sent reach it as a description.
- **audio**: the model handles voice notes directly (no transcript pre-step).
- **transcription**: whether voice notes the model is not sent reach it as a transcript.
- **video**: the model accepts video inputs natively.
- **interpretation**: whether videos the model is not sent reach it as a description or as their frames.
- **no tools**: the model cannot call tools, so this agent's tools and skills will stay silent.

The **thinking**, **vision**, **captions**, **audio**, **transcription**, **video** and **interpretation** pills are switches. Clicking one on an agent's row saves it at once; in the Edit Agent form, it is saved with the form. The other pills only tell you what the model supports.

- **thinking** turns the agent's reasoning on or off. A model that always thinks shows a locked-on thinking pill that you cannot turn off.
- **vision** decides whether the agent's model is sent pictures. Off, pictures reach the agent as they would reach a model without vision: as described by the captions switch. This covers pictures sent in every channel, pictures a tool returns (such as a screenshot), the fallback model, and side questions. A model without vision shows the pill off, and you cannot click it.
- **captions** decides what the agent gets for a picture its model is not sent. On, it gets a description written by the caption model set in [Settings → Image Captioning](/guide#settings-image-captioning). Off, it gets a note instead, and the picture is never sent to the caption model for this agent. This also holds for a picture that already has a description, such as one copied from another agent's conversation.

When the agent cannot view pictures at all (vision is off or the model has none, and captions are off or no caption model is set), the note tells it so plainly. The agent then tells the sender it cannot view pictures, rather than asking them to send the picture again.

- **audio** decides whether the agent's model is sent voice notes and audio files. Off, they reach the agent as they would reach a model without audio: as described by the transcription switch. This covers the same places as vision. A model without audio shows the pill off, and you cannot click it.
- **transcription** decides what the agent gets for a voice note or audio file its model is not sent. On, it gets a transcript from the engine set in [Settings → Transcription](/guide#settings-transcription). Off, it gets a note instead, and the audio sent in this agent's conversations is never sent to the transcription engine. This also holds for audio that already has a transcript, such as one copied from another agent's conversation. Speech on a live call in voice mode is not affected.

When the agent cannot hear audio at all (audio is off or the model has none, and transcription is off or no engine is set), the note tells it so plainly, and the agent tells the sender it cannot hear audio. The `diarize_audio` tool writes a transcript of its own, so switch that tool off too if this agent must have no way to hear audio.

- **video** decides whether the agent's model is sent videos. Off, they reach the agent as they would reach a model without video: as described by the interpretation switch. This covers the same places as vision. A model without video shows the pill off, and you cannot click it.
- **interpretation** decides what the agent gets for a video its model is not sent. On, it gets what [Settings → Video Interpretation](/guide#settings-video-interpretation) describes: a description from the video model, the video's frames as pictures, or a summary of its frames from the caption model. Off, it gets a note instead, and neither the video nor its frames are sent to the video model or the caption model for this agent. This also holds for a video that already has a description or summary, such as one copied from another agent's conversation.

With **vision** off, a video's frames are not sent as pictures: the agent gets the frame summary instead, as a model without vision does. The **captions** switch covers pictures only: a video's frame summary follows the **interpretation** switch.

When the agent cannot view videos at all (video is off or the model has none, and interpretation is off or nothing is set to interpret a video), the note tells it so plainly, and the agent tells the sender it cannot view videos.

Every switch is on for every agent until you turn it off. A [subagent](/guide#subagents) starts with the switches of the agent that spawned it.

This page is the only place the defaults change. The model picker and Think pill in [Chat](/guide#chat-model-and-thinking-for-this-conversation), and `/model` and `/think` on the other channels (the `/model` switch only from the binding's owner, see [Slash commands](/guide#chat-slash-commands)), override them for one conversation. The agent stays as you set it here.

## Tips and gotchas

:::tip Start with one agent
You do not need many agents to be productive. A single well-tuned agent with the right tools and skills usually beats five overlapping ones. Add specialized agents only when you find yourself wishing for a different tool surface or system prompt for a recurring kind of work.
:::

:::gotcha "provider not configured"
A small amber **provider not configured** pill on an agent row means the agent's selected provider does not have an API key, or its local provider is not reachable. Visit [Settings → LLM Providers](/guide#settings-llm-providers) to fix it. Until you do, the status dot on [Chat](/chat)'s model picker turns gray (**Model offline**) for that agent.
:::

:::note Editing does not rewrite history
Editing an agent does not retroactively change past replies. They keep the model and prompt they were answered with. The next turn in any conversation, old or new, uses the updated config. The exception is a conversation that carries its own model or thinking override.
:::

## Where to go next

You have now shaped an agent. The next questions are where the agent can be reached and what extra power you can give it:

- [Chat](/guide#chat): use the agent you just created.
- [Conversations & Channels](/guide#conversations-and-channels): connect your agent to Slack, Telegram, or WhatsApp.
- [Skills, Tools & MCP Servers](/guide#skills-tools-mcp): extend what your agents can do.
- [Settings](/guide#settings): configure providers, API keys, and platform-wide caps.