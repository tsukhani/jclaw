# MCP Servers

An MCP server is a program that gives your agents more tools, for example for Jira, a database or your calendar. MCP (Model Context Protocol) is an open standard, so many services offer such a server. You manage yours on the [MCP Servers](/mcp-servers) page.

:::gotcha Add only servers you trust
A server on your machine runs as your user account. A server on the internet sees everything an agent sends it.
:::

## Add a server {#add-a-server}

1. Press **Add server**.
2. Enter a **Name** with letters, digits, `-` and `_`.
3. Pick the **Transport**: **STDIO** or **HTTP (Streamable)**.
4. Fill in the fields below, and press **Create**.
5. [Test the server](/guide#mcp-servers-test), then [give it to an agent](/guide#mcp-servers-give-to-an-agent).

Only you and the Main Agent can add or change servers. Other agents cannot.

### STDIO: a program on this machine {#stdio}

JClaw starts the program itself.

| Field | What to enter |
|---|---|
| **Command** | The program, such as `npx` |
| **Arguments (one per line)** | For example `-y`, then the name of the package |
| **Environment variables** | Keys and settings that the server asks for |

The other three fields loosen the [fence](/guide#mcp-servers-fence) around the server. Leave them alone unless the server needs one.

### HTTP: a server that already runs {#http}

| Field | What to enter |
|---|---|
| **Endpoint URL** | The full address of the server |
| **Headers** | The sign-in header that the server asks for, often `Authorization` |

If you change the URL to another host or port, or between `http` and `https`, enter the headers again. JClaw does not send a saved header to an address you did not enter it for. If the server redirects JClaw to another host, change the **Endpoint URL** to the new address.

### Saved keys {#saved-keys}

JClaw hides every saved header as `••••••••`. It hides an environment variable only when its name ends in `KEY`, `KEYS` or `TOKEN`, or contains `SECRET` or `PASSWORD`. Any other variable stays readable on the page.

## Test a server {#test}

Press the flask on the server's row, **Test connection**. JClaw connects, lists the tools, and shows the result for six seconds. A failed test shows the reason.

A good test does not prove that the tools work. Give the server to an agent and try one.

## Give a server to an agent {#give-to-an-agent}

The Main Agent can use every enabled server from the start. For any other agent, open it on the [Agents](/agents) page and switch the server on under **MCP Servers**. An agent gets all of a server's tools or none. [Logs](/logs) records each call under `MCP_TOOL_INVOKE`.

:::gotcha JClaw does not ask before each call
By default, a server's tools run without your approval, also when someone else messages the agent. Give a server only to agents that need it.
:::

To make a server follow your [Tool Approvals](/guide#settings-security-tool-approvals) setting, ask the Main Agent to turn on `requiresApproval` for it. The page has no switch for this.

## Switch off or delete a server {#switch-off}

The switch on the row turns a server off for every agent and keeps its settings. The trash icon deletes the server and takes it away from every agent. You cannot undo that.

## What the fence stops {#fence}

JClaw starts every STDIO server behind a fence. An HTTP server has none, because JClaw does not start it.

| Part of your machine | A server behind the fence |
|---|---|
| Your home folder and other files | Can read and change them, as you can |
| The network | Can use it |
| JClaw's data, certificates and logs | Cannot read or change them |
| JClaw's database backups | Can read them, but not change them |
| JClaw's program files | Cannot change them |
| System folders such as `/usr`, in Docker | Cannot change them |
| Apps, files and links on a Mac | Cannot open them, or control other apps with Apple Events |
| Your keyring on Linux | Cannot reach it |

The fence protects JClaw, not your own files.

It also cannot hold back a server that controls your screen, such as computer-use. Once macOS lets such a server control the screen, the Main Agent can use it to read anything your apps can show. That includes JClaw's own folders.

## Loosen the fence {#loosen-the-fence}

Some servers do not work behind the fence. Choose the smallest change that helps:

| Setting | Turn it on for | What it allows |
|---|---|---|
| **Files in JClaw's own folders it may read** | A server that needs one file, such as a key file in `certs/` | It reads the files you list and cannot change them. JClaw always refuses `certs/.env`. |
| **May open apps, files and links on a Mac** | A server that opens an app or a sign-in page | An app it opens has no fence. |
| **Run without the fence** | A program that cannot run in a sandbox, such as chrome-devtools on a Mac | It reads and changes everything your account can. |

On Linux, a server that opens windows on your screen can also need **Run without the fence**.

:::gotcha An agent can use what you open
With either of the last two settings, an agent may be able to reach JClaw's data and saved keys through the server's tools. Use them only for servers you fully trust.
:::

Only you can change these settings. While one is on, only you can change how that server starts. JClaw also stops agents from changing the program it starts, but it cannot protect every file that the program loads. Loosen only a server whose package comes from npm, PyPI or a folder on your computer, not straight from a git repository. The Main Agent also cannot update the Node.js, `uv` or Python that the server uses.

### When JClaw refuses a loosened server {#fence-refusals}

| The message says | What to do |
|---|---|
| An agent's commands left a program running | Stop it under **Running in the background** in [Shell Execution](/guide#settings-security-shell-execution). Save again. |
| The command is a shell with a command line, such as `sh -c` | Enter the program itself as the **Command**. |
| `uv` picks the Python | Add `--python` and the full path of your Python, before the program's name. |
| The start goes through a link (Linux) | Enter the real path that the message names. For a Python environment, put a copy of the file in place of the link. |
| Project files are new (Linux) | Check the files it names, then save again and press **Accept and save**. |

If the fence cannot start at all, no STDIO server starts behind it. See [The sandbox](/guide#settings-security-sandbox).

## Answer a server's question {#questions}

A server can ask you something during a tool call, such as which account to use. In web chat, a form with **Question from** and the server's name appears above the message box.

- **Submit** sends your answers, and the call goes on.
- **Decline** tells the server that you will not answer.
- **Cancel** closes the question.

You have five minutes for all the questions of one call. The agent sees which fields you sent, but not what you entered. The server does get your answers, so do not type a password you would not give it.

Outside web chat there is no form. The agent gets the question and answers it itself, or asks you.

## Use a view in chat {#views}

Some tools come with a view, such as a table or a chart that you can click. It shows in web chat under the tool calls.

A view can run tools of its own server, put text in your message box, or open a link. It can do so only right after you click in it. It never sends a message, and it cannot read the chat, your sign-in or JClaw's data.

If you see **The view could not be loaded.**, check that the server is connected. The text result still shows.

Agents get these tools only in web chat. If a view's tools also return useful data, switch on **Offer view tools on every channel** in the server's form.

## Pictures and sound {#pictures-and-sound}

When a tool returns a picture, the chat shows it, and JClaw saves it in the agent's `tool-images` folder. JClaw deletes it with the conversation or the task run.

The agent's model gets the picture if it can see images. If not, your **Image Captioning** model describes it. The **vision** and **captions** switches on the agent's page control this.

:::gotcha JClaw cannot hide a password in a picture
It masks saved keys in text, but a key that shows in a screenshot goes to the model's provider.
:::

JClaw does not play or save sound from a server. The agent only learns that there was some.

## When a server stops answering {#stops-answering}

| Status | What it means |
|---|---|
| **CONNECTED** | It works. |
| **CONNECTING** | JClaw is starting it or connecting to it. |
| **DISCONNECTED** | You turned it off, or the connection broke and JClaw will try again. |
| **ERROR** | JClaw could not connect, or it gave up and turned the server off. Point at the status to see why. |

JClaw keeps trying to connect, less and less often. After 20 failures in a row, about 8½ hours, it sends you an alert and turns the server off. Fix it, then turn it on again. Change the number under **Reconnects** at the bottom of the page. `0` means never.

A connected server can still hang. After several failed calls, JClaw turns calls away for 30 seconds, so that the agent does not wait. The agent then sees **is failing fast: too many recent tool-call failures**. JClaw tries again by itself.

To pause a troublesome server for a moment, click the bolt on its row and press **Isolate**. The pause ends by itself, or when you press **Restore**. The bolt shows once an agent has called the server.

### If the answers are wrong {#protocol}

MCP has two versions, and JClaw picks the right one by itself. If a server connects but answers wrongly, open its form and set **Protocol** to **Handshake**, which uses the older one.

## Where to go next

- [Tools](/guide#tools): the tools built into JClaw.
- [Agents](/guide#agents): choose what each agent can use.
