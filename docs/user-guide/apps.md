# Apps

An app is a small web page that JClaw hosts for you, such as a calculator, a form or a chart. You describe what you want, and an agent builds it. Use an app for something you do often and want to do with a click.

## Create an app

1. Open [Apps](/apps) and press **Create app**.
2. Describe what the app should do. The name and author are optional.
3. If the app needs an agent while it runs, choose a **Designated agent**.
4. Press **Build in Chat →**. This opens [Chat](/chat) with a request ready to send.
5. Read the request and send it. The agent builds the app and adds it to the Apps page. If a [coding agent](/guide#coding-runs) does the work, you can keep chatting meanwhile.
6. The agent opens the finished app at the size of a phone and of a computer. If something does not fit, it has it fixed once, and tells you what is left.

**Cost** puts a price label on the card. JClaw never charges anyone.

**Effort** sets how hard the coding agent thinks. A higher level can help with a complex app, but takes longer and uses more tokens. The default is medium. Change it in Settings › **Coding**, under **acp.appEffort**.

## Use an app

Click a card to open the app in a new tab. The search bar at the bottom filters the cards by name.

To keep an app on your desktop, point at its card and press the download arrow. Only apps with an icon have it. Then use the **Install** button, or the browser menu: **Install app** in Chrome and Edge, **File → Add to Dock** in Safari. Your browser installs apps only when you open JClaw at an `https://` address.

## Change or delete an app

Point at a card to see its buttons:

- **The pencil** changes the app. Describe the change, press **Update in Chat →**, and send the request. If the new version does not fit or shows errors, the agent puts the old one back while it is being fixed.
- **The trash can** deletes the app. JClaw asks first. You cannot get the app back.

:::gotcha An app can go online
An app runs in your browser and can contact other websites. Before you use an app, make sure that you trust what it does.
:::

## Apps that use an agent

An app can send messages and files to its designated agent, and show the answer. It can use only that one agent.

JClaw treats these messages as coming from someone else, even when you use the app yourself. The agent never gets the shell or the `jclaw_api` tool there. An action that needs approval is refused, or you are asked on Telegram if [Tool Approvals](/guide#settings-security-tool-approvals) is set to **Ask**.

An app can call its agent 30 times a minute. You can raise this to 120 in the app's `app.json` file.

## The files of an app {#manifest}

Each app is a folder in `public/apps/`. It holds the web page, `index.html`, and a file that describes the app, `app.json`. If `app.json` is missing or broken, the app does not appear on the Apps page. Hidden files and log files are left out when your agent installs an app, and JClaw deletes the log files that the coding run left beside it.

| Field | What it means |
|---|---|
| `name` | The name on the card. |
| `version` | The version on the card. |
| `creator` | The author on the card. |
| `description` | What the app does. |
| `icon` | The icon file in the app's folder. |
| `price` | The price label. |
| `agent` | The number of the agent that the app may use. |
| `limit` | How many times a minute it may call the agent: 30 by default, 120 at most. |

### Call the agent from the page

The page sends a `message`, files or both to `POST /api/apps/<folder>/invoke`. JClaw answers with:

- `response`: the agent's reply.
- `files`: the files it made, each with a `url`.
- `conversationId`: the conversation, which is new for each call.

If the agent is waiting for a subagent, `response` is `null` and `status` is `"waiting"`. Code 429 means too many calls in one minute. Code 404 with `not_found` can mean that the conversation was deleted during the call: call again.

## Where to go next

- [Skills](/guide#skills): the app-creator skill builds the apps.
- [Agents](/guide#agents): set up the agent that an app uses.
