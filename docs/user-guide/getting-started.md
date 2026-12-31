# Getting Started

JClaw lets you build AI agents, give them work, and see what they did. This page takes you from a fresh install to your first conversation.

You are the only user: there is one **admin** sign-in. JClaw comes with one agent, called **main**, and you can add more.

## Your first five minutes

1. **Add a model provider.** Open [Settings](/settings) and choose **LLM Providers**. Enter an API key, or connect a model on your own machine, such as Ollama. Without a provider, no agent can answer. See [Providers](/guide#settings-providers).
2. **Set up an agent.** Open [Agents](/agents), pick an agent and choose its model. Switch on the tools it needs.
3. **Say hello.** Open [Chat](/chat), pick the agent at the top, and send a message.

JClaw saves every conversation. Find old ones under [Conversations](/conversations).

## Find your way around

The sidebar on the left has these groups:

| Group | What is there |
|---|---|
| *(top)* | [Dashboard](/): what JClaw is doing now, and what it costs. |
| **Chat** | [Chats](/chat), saved [Prompts](/prompts), [Channels](/channels) such as Slack, and past [Conversations](/conversations). |
| **Ops** | [Agents](/agents), [Subagents](/subagents), [Scrapes](/scrapes), [Apps](/apps), [Tasks](/tasks), [Reminders](/reminders), [Skills](/skills), [Tools](/tools) and [MCP Servers](/mcp-servers). |
| **Admin** | [Settings](/settings), [Memories](/memories) and [Logs](/logs). |
| **Help** | Feedback, the Guided Tour, this guide, and About. |

To jump to any page, press <kbd>⌘</kbd>+<kbd>K</kbd>, or <kbd>Ctrl</kbd>+<kbd>K</kbd> on Windows and Linux. The switch for light and dark colors is at the top right. The circled **i** in the same corner opens **About JClaw**. It shows your edition and version, the copyright and trademarks, and links to the release notes, support and the licenses. **Copy Details** copies the version details, ready to paste into a bug report.

The **Guided Tour** shows you the main pages in a few minutes. JClaw offers it when you first sign in. You can start it again under **Help**.

### The dot beside the version number

The dot at the bottom of the sidebar shows how JClaw is doing:

- **Green**: JClaw is running.
- **Red**: your browser cannot reach JClaw. Most pages fail until it is back.
- **Amber**: a newer release is available. Click the dot to go to the upgrade page.

## Staying signed in

JClaw signs you out after one hour without activity. While you use it, you stay signed in.

When you change the admin password, every other session is signed out at once. Do this if you think someone else has access.

## What to read next

Read [Chat](/guide#chat) first. Then pick what you want to do:

| I want to | Read |
|---|---|
| Change how an agent behaves | [Agents](/guide#agents) |
| Reach an agent from Telegram, Slack or WhatsApp | [Channels](/guide#channels) |
| Have work done later, or on a schedule | [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders) |
| Teach an agent a new job | [Skills](/guide#skills) |
| Connect an agent to another system | [MCP Servers](/guide#mcp-servers) |
| Read a whole website | [Scrapes](/guide#scrapes) |
| Limit what agents may do | [Memory & Security](/guide#settings-security) |
| Back up or upgrade JClaw | [Database & Maintenance](/guide#settings-database) |
| Find out what went wrong | [Logs & Dashboard](/guide#logs-and-dashboard) |

If the guide does not match what you see, use **Feedback** in the sidebar to tell us.
