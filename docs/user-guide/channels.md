# Channels

A channel lets you, and other people if you allow it, talk to an agent from Telegram, Slack or WhatsApp. You connect one on the [Channels](/channels) page.

A **binding** connects one bot or phone number to one agent. An agent can have one binding on each channel. Try the agent in [Chat](/chat) first, because problems are easier to fix there.

## Choose a channel

| | Works in groups | Needs a public address | Keep in mind |
|---|---|---|---|
| **Telegram** | Yes | No, with **Polling** | The quickest to set up |
| **Slack** | Yes, in Slack channels | No, with **Socket Mode** | You create a Slack app |
| **WhatsApp Cloud API** | No | Yes | Meta charges for replies above a free allowance. The Main Agent cannot use it. |
| **WhatsApp-Web** | Yes | No | Meta can ban the number |

## Who a bot answers

The binding decides who reaches the agent. JClaw drops every other message without a reply. The owner is the person whose id or number is on the binding: you. This table is for custom agents.

| Binding | Private messages | Groups and Slack channels |
|---|---|---|
| **Telegram** | Only the owner | Any member who addresses the bot |
| **Slack, owner set** | Only the owner | Only the owner, with an @mention |
| **Slack, no owner** | Anyone in the workspace | Any member, with an @mention |
| **WhatsApp Cloud API** | Anyone | Not available |
| **WhatsApp-Web, owner set** | Only the owner | Any member who @mentions the bot |
| **WhatsApp-Web, no owner** | Anyone | Any member who @mentions the bot |

On Telegram, people address a bot with an @mention, a reply to its message, a command that names it, or a wake word. On Slack, a reply under a post that the bot delivered, such as a task result, counts as an @mention.

### The Main Agent is stricter {#main-agent-on-channels}

A Main Agent bot answers only your own private messages. It ignores every group and channel, even when you write there. There is one exception: on Slack, it answers your reply under a post that JClaw delivered.

Without an owner, it answers no one. It also answers no one through the WhatsApp Cloud API, which cannot tell your messages from anyone else's. For a group, use a custom agent.

## What other people can do {#guests}

Everyone who is not the owner is a guest. On a binding with no owner, and always on the WhatsApp Cloud API, JClaw cannot tell who you are. There, you are a guest too.

| | For a guest |
|---|---|
| **Tools they never get** | The shell, `jclaw_api`, `agent_spawn`, `conversation_link` and the Chrome tools. You do not get them in a group or Slack channel either. |
| **Risky actions, on Telegram** | JClaw asks you in your private chat with the bot. |
| **Risky actions, on Slack and WhatsApp** | Refused. If [Tool Approvals](/guide#settings-security-tool-approvals) is on **Ask**, JClaw asks in the agent's Telegram chat with you. With no such chat, it refuses. |
| **Commands refused** | `/subagent`, `/prompt`, `/btw`, `/side`, turning `/interrupt` on or off, and changing `/model`. In a Telegram or WhatsApp group, also `/new`, `/reset`, `/compact` and `/think`. |

A tool you approved with **✓ Always** does not run unasked for a guest. On Telegram, an agent can ask a guest a Yes or No question with buttons. That answer never approves a risky action.

:::gotcha Guests can use the agent's other tools
A guest can use the other tools you switched on, such as the files in the agent's workspace and its MCP servers. Give a shared bot its own custom agent, with only what you would show those people.
:::

## Connect Telegram {#telegram}

1. In Telegram, message `@BotFather`, send `/newbot`, and copy the token.
2. Message `@userinfobot`. It replies with your numeric user id.
3. On the Channels page, open **Telegram** and press **+ New binding**.
4. Fill in **botToken**, **agent** and **telegramUserId**.
5. Leave **transport** on **Polling** and press **Save**.

The bot works at once. **Test** on its card should say **OK — connected as** and the bot's name.

**Webhook** is the other transport. It needs a [public address](/guide#channels-public-access), and JClaw registers it with Telegram for you.

**Channel defaults**, below the bindings, set how all Telegram bots behave. They cover quoting, link previews, reactions, wake words, and what an agent may do to messages.

### Use a Telegram bot in a group {#telegram-groups}

Use a custom agent's bot, and add it to the group. Telegram first shows a bot only commands and replies to its own messages. To let @mentions and wake words through, do one of these:

- Make the bot an admin of the group. You can switch off all its admin rights.
- Send `/setprivacy` to BotFather and turn privacy mode off. Then remove the bot from the group and add it again.

Set wake words in **mentionPatterns**, under **Channel defaults**.

## Connect Slack {#slack}

1. Create an app at api.slack.com/apps.
2. On the Channels page, open **Slack** and press **+ New binding**. **How to create a Slack app and get its credentials** has every step, scope and event.
3. In Slack, add the scopes, install the app, and copy its token to **botToken**.
4. Pick the **agent** and a **transport**.
5. Fill in **owner user id** with your Slack member id. The Main Agent requires it.
6. Press **Save**, then add the events in Slack.

:::gotcha A blank owner opens the bot
Without an owner user id, anyone in the workspace can message the bot.
:::

| Transport | What it needs |
|---|---|
| **Events API (public URL)**, the default | A [public address](/guide#channels-public-access) and **signingSecret**. Turn Socket Mode off in Slack. Copy the two Request URLs from the binding's card to **Event Subscriptions** and **Interactivity & Shortcuts**. |
| **Socket Mode (no public URL)** | Turn Socket Mode on in Slack. Paste an app-level token with the `connections:write` scope into **appToken**. |

If no message arrives, check that the transport matches the Socket Mode switch in Slack. **Test** does not check this. In Slack, type commands with `!`, as in `!help`.

## Connect WhatsApp {#whatsapp}

### With the Cloud API {#whatsapp-cloud-api}

1. Turn on a [public address](/guide#channels-public-access).
2. Open **WhatsApp** and press **+ New binding**. Leave **transport** on **Cloud API (official)**.
3. Copy **phoneNumberId**, **accessToken** and **appSecret** from Meta for Developers. Make up a **verifyToken**.
4. Pick a custom agent and press **Save**. JClaw checks the credentials with Meta.
5. In your Meta app's webhook settings, paste the **Callback URL** and the same verify token.
6. If the card warns that the app is not subscribed, press **Subscribe**. The access token needs the `whatsapp_business_management` permission.

**Costs:** Meta allows 1,000 free replies a month for each number, then charges. The card shows the count.

**Late replies:** after 24 hours of silence, Meta accepts only an approved message template. Set **templateName** and **templateLanguage**, or late replies fail.

**Messages the agent sends first**, such as a daily briefing, go to the **default recipient**.

**Failed replies:** the card shows a warning for 24 hours. JClaw does not send the reply again. Error 131042 means a problem with your payment method at Meta.

### With WhatsApp-Web {#whatsapp-web}

:::gotcha Meta bans numbers for this
This is an unofficial client, and it breaks WhatsApp's terms. Use a second number that you can afford to lose.
:::

1. Press **+ New binding** and choose **WhatsApp-Web (unofficial)**.
2. Enter your own phone number in **owner number**. If you leave it blank, anyone can message the bot.
3. Pick the **agent**, press **Save**, then press **Pair** on the card.
4. On the phone with the bot's number, open WhatsApp → Settings → Linked Devices → Link a Device. Scan the code. The panel then says **Connected ✓**.

If the panel says **WhatsApp sent no pairing code**, close it and wait a few minutes. Then press **Pair** again. If it says **The pairing code is no longer valid**, close it and press **Pair** again.

**If you remove the bot under Linked Devices**, it goes offline. To bring it back, press **Pair** and scan a new code.

## Give JClaw a public address {#public-access}

You need this only for a Telegram webhook, the Slack Events API or the WhatsApp Cloud API. The Channels page has two ways, and only one can be on.

| Card | What it needs | What the internet can reach |
|---|---|---|
| **Tailscale Funnel** | Tailscale installed and signed in. Press **Enable Funnel**. | All of JClaw, its sign-in page included |
| **WireGuard** | Your own server with a public name and an HTTPS certificate, joined to this machine by a WireGuard tunnel | Only what your server forwards |

For WireGuard:

1. On the server, forward paths that start with `/api/webhooks/` to JClaw through the tunnel. Forward nothing else.
2. Enter the server's `https` address in **Public base URL**.
3. Press **Enable WireGuard**. The card should say **answering**.

With nginx, the rule looks like this. Replace `10.0.0.2` with this machine's address on the tunnel, and `9000` with JClaw's port.

```nginx
location ^~ /api/webhooks/ {
    proxy_pass http://10.0.0.2:9000;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $remote_addr;
    proxy_set_header X-Forwarded-Proto https;
}
```

### When the server's address changes {#wireguard-reconnect}

On a Mac, JClaw can restart a tunnel of the WireGuard app when the address stops answering. To keep the tunnel off, press **Disable WireGuard** first. On Linux, run `reresolve-dns.sh` from wireguard-tools on a timer.

## When a bot does not answer {#bot-offline}

| What you see | What to do |
|---|---|
| **JClaw keeps trying to connect it.** | Wait, or check your network. JClaw tries again at least every 5 minutes. |
| **JClaw does not try again: check the bot's settings.** | Telegram or Slack refused a token. Press **Edit binding**, paste the right one, and check that the binding is on. |
| No error on the card | Check [who the bot answers](/guide#channels-who-a-bot-answers). Dropped messages are in the [Logs](/logs). |
| The person gets **This message could not be answered.** | The Logs say what failed. |
| A Slack message got no answer after JClaw was off | With the Events API, Slack drops a message after about five minutes. Send it again. |

## Messages while an agent is busy {#busy}

On Telegram and Slack, a new message stops the reply to the same person's last one. JClaw deletes the unfinished reply, and the agent answers both messages. The stopped reply still costs what it used. `/interrupt off` makes new messages wait.

On WhatsApp, new messages wait until you let them interrupt. On [Channels](/channels), press **Edit binding** on the connection's card and turn on **let new messages interrupt**. It then applies to every chat of that number.

`/stop` stops a reply. In a group, a guest can stop only the reply to their own message. `/queue` lists the sender's waiting messages, and `/queue clear` drops them. From JClaw, open the conversation in Chat and press **Stop generating**.

## Read channel chats in JClaw {#how-channels-and-conversations-connect}

Each private chat or group has one conversation with the agent. Everyone in a group shares it. You can read them all on [Conversations](/conversations). `/new` starts a fresh one. See [Slash Commands](/guide#slash-commands).
