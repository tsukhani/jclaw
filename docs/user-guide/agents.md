# Agents

An agent is an AI assistant with its own model, tools, skills, files and memories. You create and change agents on the [Agents](/agents) page.

## The Main Agent and custom agents {#main-agent-vs-custom-agents}

| | Main Agent | Custom agents |
|---|---|---|
| **Rename, switch off, delete** | No | Yes |
| **Shell and JClaw's own API** | On | Off until you switch them on |
| **Shell commands** | You choose how strict the [sandbox](/guide#settings-security-sandbox) is | Always in the full sandbox |
| **On a channel** | Answers only you, and ignores groups. See [who a bot answers](/guide#channels-who-a-bot-answers). | Can answer other people and groups |

Chat opens on the Main Agent. For most work, one agent is enough. Add a custom agent for other tools, another model, or a bot for other people.

## Create an agent

1. Set up a provider in [LLM Providers](/guide#settings-providers-llm-providers).
2. Press **New Agent**.
3. Enter a **Name**. It can hold letters, digits, hyphens and underscores. Names that differ only in capital letters count as the same name.
4. Pick an **Agent type**, a **Default Provider** and a **Default Model**.
5. Save. Then open the agent from the list to set its tools, skills and files.

| Agent type | Choose it when |
|---|---|
| **Personal** | The agent works for one person. Its files include a profile of that person. |
| **Service** | The agent works for whoever talks to it, such as a shared channel. It keeps no profile of an owner, and does not take `/btw` or `/side`. |

:::gotcha Changing Personal to Service
The change deletes the agent's `USER.md` and `BOOTSTRAP.md`, and you cannot undo it. The agent keeps its memories, so review them.
:::

## Change an agent {#basics}

Press the agent's name. Save the first section yourself. The switches below it save at once.

**Fallback Provider** and **Fallback Model** take over when the default provider keeps failing or is not configured. With **None**, the message fails instead.

New settings apply from the next message, in old conversations too. A conversation with its own model or thinking choice keeps it.

**provider not configured** means that the provider has no key, or that JClaw cannot find the model. Fix it in Settings.

You can also ask the Main Agent to do this. It cannot change an agent's type or its access to coding harnesses.

## Choose what an agent can see and hear {#capability-pills}

Labels on each agent show what its model can do. Most are switches. The picture, audio and video switches start on.

| Switch | On | Off |
|---|---|---|
| **thinking** | The model reasons before it answers. | It does not. A locked label means the model always thinks. |
| **vision** | The model gets pictures. | Pictures follow **captions**. |
| **captions** | A picture the model does not get becomes a description. | The agent gets a note, and the picture never goes to the caption model. |
| **audio** | The model gets voice notes and audio files. | Audio follows **transcription**. |
| **transcription** | Audio the model does not get becomes a transcript. | The agent gets a note, and the audio in its conversations never goes to the transcription engine. |
| **video** | The model gets videos. | Videos follow **interpretation**. |
| **interpretation** | A video the model does not get becomes a description, frames or a summary. | The agent gets a note. No video or frame goes to the video or caption model. |

The `diarize_audio` tool makes its own transcripts. Switch it off too if the agent must not hear audio.

**no tools** means that the model cannot use tools or skills.

## Choose tools, skills and MCP servers {#tools}

Each [tool](/guide#tools) has a switch. Most start on. The exceptions:

| Tools | Main Agent starts | Custom agents start |
|---|---|---|
| Image, video and audio generation, printing, `skill_read`, and the Chrome tools | Off | Off |
| `exec` (the shell), `jclaw_api`, `agent_spawn`, `memory`, `browser`, `conversation_search`, `conversation_tag`, `conversation_link` | On | Off |

If someone else writes, or others can read the reply, the agent does not get the shell, `jclaw_api`, `agent_spawn`, `conversation_link` or the Chrome tools.

**[Skills](/guide#skills).** Switch on the skills the agent may use. It needs the `filesystem` tool to read them. To keep `filesystem` off, switch on `skill_read` instead.

**[MCP Servers](/guide#mcp-servers).** This section appears when a server is connected. You switch on whole servers. A custom agent starts with none.

## Tell an agent who it is {#workspace-file-contents}

JClaw builds the agent's prompt from its files, skills and core memories. You edit five files on the agent's page:

| File | What to write in it |
|---|---|
| `SOUL.md` | The agent's character and values |
| `IDENTITY.md` | How it describes itself and how it talks |
| `USER.md` | What it should know about you. The `Name:` line is what it calls you. |
| `BOOTSTRAP.md` | What it does in a first conversation, such as asking your name |
| `AGENT.md` | Notes it needs in every reply |

A **Service** agent has no `USER.md` or `BOOTSTRAP.md`. A saved change applies from the next reply. **Inspect prompt** shows the full result.

When someone else uses the Main Agent, such as a visitor to a hosted app, it ignores `USER.md`, `BOOTSTRAP.md` and your memories. It cannot open its workspace files then.

## Approve an agent's changes to its files {#approve-file-changes}

An agent can edit these files itself. Its change applies at once only when all of this is true:

- You asked in a chat that only you read, such as the web chat.
- That conversation has read nothing from outside. Web pages, command output, files people sent, and messages from other people, agents, tasks or alerts all count as outside.
- The new text passes a check for prompt injection, which is text that tries to give an agent orders.

Any other change waits for you, and so does an edit made outside JClaw. Until you decide, the agent keeps the approved version.

A waiting file has an amber dot. Press **Show changes**, then **Approve** or **Reject**. **Undo** takes back a change that applied on its own.

If JClaw marks text in red, read it before you approve. **Remove hidden characters** deletes characters you cannot see. Save the file afterwards.

## Manage the agent's workspace {#workspace-manager}

The workspace is the agent's own folder. The **Workspace** panel lists everything in it.

- **Back up** downloads it all as one zip. You can also download one file or folder.
- **Select** lets you delete several entries together. A folder goes with everything in it. You cannot delete the five files above.

## Other settings on the page {#other-sections}

| Section | What it does |
|---|---|
| **Folders Outside the Workspace** | Lets a custom agent [work in other folders](/guide#tools-folders) with the shell and the file tool. |
| **ACP External Harness** | Lets a custom agent start [coding runs](/guide#coding-runs), which work outside JClaw's tool and workspace limits. |
| **Memory Autocapture** | Saves lasting facts from conversations as [memories](/guide#memory). Starts on. |
| **Compaction model** | Summarizes older messages in long chats. It reads them, so pick a model you trust. |
| **Core memories** | Counts the memories that load every time. **Migrate excess** moves those over the limit to other categories. |
| **Content Compression** | Shortens large tool results to save tokens. Starts on for the Main Agent only. |
| **Standing Tool Approvals** | Tools you approved with **✓ Always**. They count only on your own messages. **Revoke** takes one back. |
| **Shell Allowlist** | The commands this agent may run, from [Settings](/guide#settings-security-shell-execution) and its skills. |

## Give the Main Agent a freer shell {#shell-exec-privileges}

**Shell Exec Privileges** appears only on the Main Agent. Both switches are off by default.

| Switch | What it allows |
|---|---|
| **Bypass allowlist** | Any shell command, not only those on the allowlist. Switch it on only if you accept that risk. |
| **Allow global paths** | Commands can start in any folder, and the file tool can open files outside the workspace. JClaw's data and certificates stay closed. Its logs and program files are read-only, and in Docker so are system folders such as `/usr`. |

Neither switch loosens the sandbox.

## What jclaw_api lets each agent do {#jclaw-api-permissions}

With `jclaw_api`, an agent can read and change JClaw itself. The tables cover this tool only. **Custom agent** means one with `jclaw_api` on. **Its own** means what belongs to that agent.

### Conversations, tasks and activity

| What | You | Main Agent | Custom agent |
| --- | --- | --- | --- |
| Read, rename, star, pin, tag or link conversations | All | Every agent's | Its own |
| Change a conversation's model or thinking level | Yes | Yes | No |
| Delete a conversation or message, stop a reply, or send a chat message through the API | Yes | No | No |
| Run now, pause, resume, reorder, steer or cancel messages waiting in a Queue | Yes | No | No |
| Create, change, run, pause or delete tasks, and read their runs | All | Every agent's | Its own, without choosing the model |
| Mark a task as trusted, or clear the task run history | Yes | No | No |
| Read, stop or delete subagent runs, scrape jobs and background programs | All | Every agent's | Its own |
| Notifications, video jobs, and cost and latency figures | All | Every agent's | Its own |

### Agents, prompts and skills

| What | You | Main Agent | Custom agent |
| --- | --- | --- | --- |
| Read an agent's settings, tools and skills | All | Every agent's | Its own |
| Create an agent, or change its model, prompt or other settings | Yes | Yes | No, not even its own |
| Delete an agent, switch its tools or skills, give it `jclaw_api`, or manage its files, skill secrets and approvals | Yes | No | No |
| List and read saved prompts | Yes | Yes | Yes |
| Create, change, delete, generate or export prompts | Yes | Yes | No |
| Import prompts | Yes | No | No |
| Read skills, tools, slash commands, prompt categories, time zones, hosted apps, and the status of JClaw, speech, image, video, OCR and printers | Yes | Yes | Yes |
| Add, rename or delete a skill in **Global Skills**, or install one on an agent | Yes | No | No |

### Servers, providers and settings

| What | You | Main Agent | Custom agent |
| --- | --- | --- | --- |
| Read, add, change, remove or test MCP servers | Yes | Yes | No |
| Read the configuration, providers and model router; create, rename or delete a provider; add, change or remove its models; set the router's lists; refresh prices | Yes | Yes | No |
| Set the model for image captions, speaker labels, Chrome page search, skill cleaning, subagents or coding agents, and the multipliers for token estimates | Yes | Yes | No |
| Change any other configuration key, or a log level | Yes | No | No |

### Channels and maintenance

| What | You | Main Agent | Custom agent |
| --- | --- | --- | --- |
| See which channel kinds are active | Yes | Yes | Yes |
| Read the channel setup | Yes | Channel settings and WhatsApp links | Its own WhatsApp links |
| Add, change or remove a Telegram, Slack or WhatsApp link | Yes | No | No |
| Read metrics, circuit breakers, and the restart, upgrade and Java status | Yes | Yes | No |
| Restart JClaw, from a conversation (never from a scheduled task) | Yes | Yes | No |
| Upgrade, back up, restore, repair or compact | Yes | No | No |
| Memory, logs, sign-in and password, Tailscale Funnel and WireGuard, Chrome, telemetry and the software factory | Yes | No | No |

### Limits on jclaw_api {#jclaw-api-limits}

- A custom agent without the switch has none of this. Only you switch `jclaw_api` on, under **Tools** on the agent's page.
- A subagent never has it, whatever the agent that started it has. The agent that runs evals never has it either.
- An agent is offered it only in a chat whose replies only you read, such as the web chat.
- A custom agent's task delivers into a web chat only if that agent can reach the chat. Deliveries that you or the Main Agent set are exempt.
- Every change made through `jclaw_api` still goes through [Tool Approvals](/guide#settings-security-tool-approvals).

## Switch off or delete an agent {#enabling-and-disabling}

Switch off a custom agent on its row, and you cannot connect it to a new channel. Other agents cannot hand it work. It still answers in Chat and on channels already connected. To silence a bot, switch off its binding on [Channels](/channels).

JClaw switches off a custom agent when neither its model nor its fallback model is available, and on again when one is. An agent that you switched off stays off.

:::gotcha Deleting an agent
This also deletes its conversations, tasks, memories, channel connections and workspace files. You cannot undo it. To keep the files, press **Back up** first. **Delete All** does this to every custom agent.
:::
