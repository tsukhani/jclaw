# Conversations & Channels

So far, this guide has covered chat inside the JClaw web app. This section covers two things that extend the base loop:

- **Conversations**: every thread the platform has ever had, searchable and exportable.
- **Channels**: how to make an agent reachable outside the web app, over Slack, Telegram, or WhatsApp.

JClaw separates these two concepts on purpose: a **conversation** is a thread of messages; a **channel** is the surface that thread came in on. [Chat](/chat) is the built-in surface, and external channels are the extra layer.

## Conversations

The [Conversations](/conversations) page is a searchable archive of every top-level thread you have ever had. It spans [Chat](/chat), Slack, Telegram, and WhatsApp, plus the threads owned by [voice-mode](/guide#chat) sessions and by [app](/guide#apps) invocations. Subagent-run transcripts belong to their parent conversation and live on the [Subagents](/subagents) page, not here.

The two buttons beside the page title switch between **List**, every conversation in one list, and **Linked groups**, which shows linked conversations together (see [Linked groups](/guide#conversations-and-channels-linked-groups) below). The address keeps the choice, so a refresh or a shared link opens the same one.

### Filtering and search

The filter bar at the top of the page accepts free-text keywords and typed keys:

| Key          | Example                | Matches                                                            |
|--------------|------------------------|--------------------------------------------------------------------|
| `q:`         | `q:morning`            | Lucene full-text on the conversation's messages.                    |
| `name:`      | `name:planning`        | Substring match on the conversation's name. |
| `channel:`   | `channel:slack`        | Restrict to one of `web`, `slack`, `telegram`, `whatsapp`, `voice` (voice-mode sessions), or `app` (app invocations). |
| `agent:`     | `agent:main-bot`       | Conversations served by a specific agent.                           |
| `peer:`      | `peer:123456789`       | The chat the thread belongs to: a Telegram user or group chat id, a Slack DM or channel id, a WhatsApp number or group id, an app's slug, or your username for web chat. |
| `starred:`   | `starred:true`         | Only starred conversations. `starred:false` shows only unstarred ones.  |
| `side:`      | `side:true`            | Only side conversations started with `/side`. `side:false` leaves them out. |
| `tag:`       | `tag:"q3 launch"`      | Conversations that carry this tag. It matches the whole tag, and case and extra spaces do not matter. Put a tag with a space in quotes. Give `tag:` more than once to see the conversations that carry every one of the tags. |

Tokens combine. `q:retro agent:scrum-bot channel:slack` shows Slack conversations from the scrum-bot agent whose messages mention "retro". Clear a filter chip with the **×** on it, or remove the token from the bar.

JClaw keeps an index of your messages, tasks, and subagent runs, so a text search answers fast. When a start finds that index incomplete, for example after a power cut, JClaw rebuilds it from its database. You can use JClaw meanwhile. The more messages you have, the longer it takes. Until it ends, a text search on [Conversations](/conversations), [Tasks](/tasks), [Reminders](/reminders), or [Subagents](/subagents) can miss matches, and newer messages are found before older ones. A note under the search box says when results can be missing, and [Settings › Database](/guide#settings-the-health-strip) shows how far the rebuild has got. When it ends, the page runs your search again.

On Conversations and Subagents, **Delete all matching** with a text search could delete more than the list shows while the rebuild runs. It waits until your search has run again after the rebuild ends, even when the rebuild failed.

When you ask an agent about an earlier conversation, its search tells it that matches can be missing. The searches on [Skills](/skills) do not use this index, so a rebuild does not affect them. [Memories](/guide#memory-the-memories-page) have an index of their own.

### What each row shows

| Column                | Meaning                                                                              |
|-----------------------|--------------------------------------------------------------------------------------|
| **Name**              | The conversation's name: its first user message (truncated) until you rename it. A side conversation also says "Side of" and the conversation it started from, with "(deleted)" once that one is deleted. A conversation an agent is working in right now shows a blue **Running** badge, one whose background work is still going a badge such as **2 in background**, and one where a question waits for your answer an amber **Waiting for you** badge (see [Running conversations](/guide#conversations-and-channels-running-conversations) below). The conversation's tags show under the name. |
| **Channel**           | Where it came in from.                                                               |
| **Agent**             | Which agent answered.                                                                |
| **Peer**              | The chat the thread belongs to. See `peer:` above.                                   |
| **Messages**          | Every message saved in the thread, tool calls and their results included. It is the number the context meter in [Chat](/guide#chat) shows as **All saved messages**. |
| **Last Activity**     | When the thread last changed.                                                        |
| **Actions**           | **Edit tags**, Rename, Pin, **View details** (a read-only page for the thread), and **Quick preview**. |

Click any row to open the conversation in [Chat](/chat). With the keyboard, <kbd>Tab</kbd> to a table, then the up and down arrow keys move between its rows and <kbd>Enter</kbd> opens the row you reached. <kbd>Tab</kbd> from a row goes on to that row's own buttons. When the list refreshes, the conversation you reached keeps the focus wherever its row moved. It is read-only if it came from a subagent run. It is fully editable if it is your own thread.

**View details** opens a read-only page for the thread: its channel, agent, peer, message count and dates, its links (see [Links](/guide#conversations-and-channels-links) below), token totals (input, cached, output, average speed, cost, and cache savings), then every message. The cost adds up each reply's cost as Chat shows it, billed or estimated from list price, with the same chip when the bills differ from their estimate; when a provider billed any reply, hover, focus or tap the cost to see how much was billed and how much is estimated; cache savings are worked out from list prices. The totals include the conversation's `/btw` side answers, and **Side answers** says how many there were. Hover, focus or tap the **Cached**, **Saved** or **Side answers** figure to see what it counts. Assistant replies render as Markdown, math included, the same as in Chat, and name the model that answered. A routed reply adds `(auto: <class>)`. User and tool messages show as raw text. **Open in Chat** and **Export conversation as Markdown** sit in the page header. The thread's tags show under its name, and you can add and remove them there as on the list.

Every summary JClaw stored for the thread shows as a dashed marker after the last message it covers, for example **Summary 2 · 24 earlier messages summarized**, numbered in the order they were written. Its label says whether the agent still reads it: **In use**, **Merged into summary 3** when a later summary took its place, or **Set aside by /reset**. Click a marker to read the summary itself, which model wrote it and when, the messages it covers, and the summaries it merged. A summary divider in [Chat](/guide#chat) opens this page at its marker, already open. The Markdown export includes each summary as a quoted block in the same place.

### Running conversations

A conversation is running while an agent works on a reply in it, from any channel. Its name carries a blue **Running** badge with the time the reply has taken so far, such as **Running 1:05**, counting up each second. Hold the pointer on the badge to read "A turn has been running for 1:05". When you ask the Main Agent to restart JClaw, the badge shows **Running** with no time in that conversation from the end of the agent's reply until JClaw stops, and again once JClaw is back, while it sends the message that begins "JClaw is back after the restart you asked for."

Some work goes on after the reply ends: subagent runs, coding runs and page scrapes the conversation started, and task runs that report to it or send their output to it. While any of it is going, the conversation counts as running too, and its name carries a second badge with how many there are, such as **2 in background**, with or without a reply in progress. Hold the pointer on it to read, for example, "2 background jobs are still going. Chat lists them under Background." A scrape that is paused, or that restarts stopped, does not count: it does nothing until you resume it. Open the conversation to see each one, and stop it, in Chat's [Background](/guide#chat-background-work) section.

A conversation where a question waits for your answer carries an amber **Waiting for you** badge, before its **Running** badge. The question is a coding run asking to change JClaw's own files (see [Coding runs that edit JClaw's own files](/guide#subagents-edit-jclaw)) or an MCP server asking you something (see [Questions from a server](/guide#skills-tools-mcp-questions-from-a-server)). The badge looks the same for both, and for one question or several. Hold the pointer on it to read, for example, "A question waits for your answer. Open the conversation to answer it by 17:33." Click the row to open the conversation, where the question waits above the message box. The badge goes once the question is answered or declined, once its time runs out, and once its reply is stopped. The **Running** heading counts the conversations that wait, as in **Running · 1 waiting for you**. With a screen reader, the page also says when a conversation starts or stops waiting for you.

Running conversations sit in their own **Running** section at the top of the page, above **Pinned**, with how many there are beside the heading. They are left out of **Pinned** and of the list below while they run, so each one shows once, and a pinned conversation that is running shows under **Running**. The section follows the filter bar, as **Pinned** does.

The page keeps up on its own. When a reply or background work starts, its conversation moves up into **Running**, and when the last of it ends the conversation goes back to where it was. The **Waiting for you** badge comes and goes the same way. You do not need to reload. A rename or a tag edit you have open is not interrupted: the page waits until you finish, then moves the rows. If you had selected a row that moves into **Running**, it is no longer selected, so **Delete N** counts only the rows you can see.

### Naming, starring, and pinning

Three per-row actions help you organize the archive as it grows:

- **Rename**: the pencil icon turns the name into a text field. Enter saves. Escape discards. Clicking away saves. The new name is at most 100 characters and shows up everywhere the platform names the conversation: this list, the [Chat](/chat) header, the command palette, and the conversation's own page.
- **Star**: the star beside the name marks a conversation as a favorite. Starring changes nothing about the thread. It gives you `starred:true` as a filter, which combines with every other filter key.
- **Pin**: the pushpin icon lifts a conversation into a **Pinned** section above the list. It stays there on every page of results. Up to **10** conversations can be pinned at once. JClaw refuses an eleventh rather than silently unpinning one of the others. Pinned conversations still obey the filter bar: a pinned thread that does not match your filter drops out of the section with everything else.

Starring and pinning are independent. A conversation can be either, both, or neither.

### Tags

Tags are short labels you give conversations, such as `q3 launch` or `invoices`, so you can find related threads later. A conversation's tags show as chips under its name.

- **Add a tag**: click the tag icon in the row's **Actions**. Type a tag and press Enter or a comma. Several tags separated by commas are added together. As you type, JClaw suggests tags you already use, the most used first. Click one to add it.
- **Remove a tag**: click the **×** on its chip while the editor is open.
- **Close the editor**: click the tag icon again, or press Escape with nothing typed. Escape with text typed clears the text.

Adding or removing a tag changes only that tag. A tag an agent added while the page was open stays, and shows as a chip after your next change.

JClaw stores each tag in lowercase, with extra spaces removed, so `Q3  Launch` becomes `q3 launch`. A tag has at most 40 characters and cannot contain a comma. A conversation has at most 20 tags. If JClaw refuses a tag, the reason shows under the editor and nothing changes. A subagent run's transcript takes no tags.

Use `tag:` in the filter bar to list the conversations that carry a tag. It combines with every other filter key, and a saved view keeps it. Add `tag:` twice, as in `tag:design tag:bug`, to see only the conversations that carry both tags. When you type `tag:`, the bar suggests the tags you already use, with how many conversations carry each. Pick one with the arrow keys and Enter, or click it. You can also click a tag chip on a row to add that tag to the filter. An agent with the `conversation_tag` tool can tag its own conversations too (see [Agents](/guide#agents)). An agent, with that tool or with `jclaw_api`, adds or removes only the tags it names. It cannot replace a conversation's whole tag list, so your other tags stay.

### Links

A link joins two conversations that belong together, such as a planning thread and its retro. Links go both ways, and they chain: when A is linked to B and B to C, all three are one group.

- **Link a conversation**: open the thread's **View details** page. Under **Linked conversations**, type part of the other conversation's name, then click it in the list that appears. The list leaves out this conversation and the ones already linked.
- **Remove a link**: click the **×** beside it.
- **Open a linked conversation**: click its name.

A side conversation started with `/side`, or with **Continue as a side conversation**, is always linked to the conversation it started from. Its link is marked **side link** and has no **×**. If JClaw refuses a link, the reason shows under the list and nothing changes. A subagent run's transcript takes no links. An agent with the `conversation_link` tool can link its own conversations too (see [Agents](/guide#agents)).

### Linked groups

**Linked groups** shows each group of linked conversations as its own section, the group with the newest activity first. The section's header shows the name of the group's oldest conversation and how many conversations the group holds. Click the header to fold the group away, and click it again to open it. Its rows have the same columns and actions as the list.

Below the groups, **Not linked** lists every other conversation, a page at a time, pinned and running ones included. This view has no **Pinned** section, no **Running** section and no **Delete all**: the groups would be left out of what it deletes. A running conversation keeps its place and shows its badges. Switch to **List** to use any of them.

A group with a conversation waiting for your answer says so in its header, as in "· 1 waiting for you", whether it is open or folded. **Not linked** counts its conversations that wait on every page, and says when they are not on the page shown, as in **Not linked · 1 waiting for you, not on this page**.

The filter bar works in both parts. A group shows whole when any one of its conversations matches the filters, so you can see what a match is linked to. With several `tag:` filters, one conversation in the group must carry all of the tags.

### Exporting

The **Export** button in the filter bar downloads `conversations.csv`: the running and pinned conversations plus the rows on the current page of results. In **Linked groups**, it holds the groups' conversations plus the **Not linked** rows on the current page. It is useful for audit, sharing, or feeding into another tool.

### Deleting

Select one or more rows and click **Delete N** to delete them. Deletion removes the thread and all its messages permanently. There is no undo.

**Delete all** (it reads **Delete all matching** while a filter is on) skips pinned conversations and running ones, the same way it skips subagent transcripts. It deletes exactly the rows the list shows you a count of, a `tag:` filter included. It is only in **List**. To delete a pinned conversation, unpin it first. To delete a running one, wait for its reply and background work to end, or stop them in [Chat](/chat).

:::gotcha Cascade
Deleting a conversation cascade-deletes every subagent run spawned from it. That removes both the child transcripts and their audit rows on the [Subagents](/subagents) page. If you want to keep a child transcript, open it from [Subagents](/subagents) and use [Chat](/chat) → **Export as Markdown** *before* you delete the parent. The file holds only the messages' text, and only the messages the page has loaded. Click **Load earlier messages** first to include older ones.
:::

## Channels

[Channels](/channels) lets you reach the same agents from outside JClaw. The page shows three cards, one per supported external surface:

- **Telegram**: per-bot bindings. Each routes to its own agent.
- **Slack**: per-app bindings (one Slack app per agent). Each routes to its own agent.
- **WhatsApp**: per-number bindings (one WhatsApp number per agent). Each routes to its own agent.

Each card shows its current status: `<N> active` (one or more enabled bindings) or `not configured` (no enabled bindings). A Telegram or Slack bot JClaw could not connect counts as `<N> offline` instead.

The Main Agent ignores groups. Nothing stops its bot joining a group or channel, since Telegram, Slack and WhatsApp decide who joins, but once there it answers no one, not even you, and says nothing about why. On every channel it answers only your own direct messages, and on Slack your own replies under the posts JClaw delivers, such as task results. Add a custom agent's bot to a group or channel instead. On WhatsApp it uses only WhatsApp-Web, never the Cloud API. [Who a bot answers](/guide#conversations-and-channels-who-a-bot-answers) has the details.

The basic idea is the same across all three:

1. On the channel's card, you create one or more **bindings**. Each binding holds that channel's credentials (bot tokens, signing secrets, webhook strings) **and** the [agent](/guide#agents) it routes to. Agent selection is required. There is no "unbound → Main Agent" default for external channels.
2. Add as many bindings as you like, one per agent, so multiple bots or numbers can coexist. Each runs a different agent.
3. JClaw routes incoming messages to the binding's agent and streams replies back over the same channel.

External messages flow into the same [Conversations](/conversations) page as web chat. So you can read the full history in-app without bouncing between Slack and Telegram.

Below the three cards sit two **Public access** cards. Each one gives this instance a public HTTPS address, so the webhook transports below (a Telegram webhook, the Slack Events API, the WhatsApp Cloud API) get a URL that Telegram, Slack and Meta can reach. Only one of the two can be on at a time. Turning one on turns the other off, and a configuration change that would leave both on is refused. The binding forms fill in the address of whichever card is on.

**Public access — Tailscale Funnel** exposes this instance to the public internet through Tailscale Funnel, with no other setup. Funnel publishes the whole port, so the one switch covers every channel. The card shows the public URL while the switch is on, reports a Tailscale disconnect, and resumes on its own once Tailscale reconnects. When Tailscale is not installed on this computer, the card reads **not installed**, says so with a link to the download page, and shows no **Enable Funnel** button. Install Tailscale, sign in, then reload the page. If the switch was already on, **Disable Funnel** stays so you can turn it off.

**Public access — WireGuard** uses a server you already have instead: a machine with a public name and an HTTPS certificate, joined to this machine by a WireGuard tunnel. A reverse proxy on that server sends webhook requests over the tunnel to JClaw. Keep the tunnel running in WireGuard: JClaw only restarts it when the server's address changes, as described below. To set it up:

1. On the server, forward every path that starts with `/api/webhooks/` to JClaw's address on the tunnel. Forward only that prefix: the rest of JClaw stays private.
2. On the card, enter the server's address in **Public base URL**, for example `https://jclaw.example.com`. It must be an `https` address with no path.
3. Click **Enable WireGuard**.

JClaw then checks the address: it sends a one-time code to `/api/webhooks/reachability` at that address and waits for it to come back through the tunnel. The card shows the address and **answering** when the code comes back, or **not answering** and the reason when it does not. JClaw checks again every minute while the switch is on, so the card shows when the address stops answering and when it answers again. Use **Save and check** after you change the address.

The WireGuard app on a Mac looks up the server's name only when the tunnel starts. So when the server's address changes, the app keeps sending to the old address, though it still shows the tunnel as connected. When the address fails two of the minute checks in a row, JClaw stops the tunnel and starts it again, and the app looks up the name again. Only the minute checks count: a check you start with **Save and check** does not. If the address still does not answer, JClaw does this again only once the server's name points to an address it did not point to at the last reconnect. Every tunnel in the WireGuard app whose server name points to the same address as the **Public base URL** counts. When there is none, or more than one, even if only one of them is connected, JClaw does nothing and says why in the logs, once each time the address stops answering. When there is one, JClaw reconnects it only while it is connected. A tunnel that `wg-quick` runs on a Mac, for example one set up with Homebrew's wireguard-tools, is not in the WireGuard app, so JClaw does not reconnect it. Each reconnect shows in the logs.

If a tunnel that JClaw stopped does not connect again, JClaw starts it again at each later failed check that finds it disconnected, also after JClaw restarts. It stops once the tunnel connects, the address answers, or you click **Disable WireGuard**. JClaw never changes the tunnel's settings, and it never starts a tunnel that it did not stop itself. But while JClaw is waiting for a tunnel it stopped to connect again, it cannot tell that you turned that tunnel off, and it starts it again: to keep the tunnel off then, click **Disable WireGuard**.

On Linux, and in the Docker image, JClaw does not reconnect the tunnel. On a Linux computer, run the `reresolve-dns.sh` script from wireguard-tools (in its `contrib/reresolve-dns` folder) on a systemd timer instead, for example every minute, with the tunnel's name, such as `reresolve-dns.sh wg0`. It looks up the server's name again and sends to its new address. Run it as root: it reads the tunnel's settings from `/etc/wireguard/<name>.conf`, such as `/etc/wireguard/wg0.conf`.

When JClaw finds no WireGuard on this computer, the card warns you and links the download page, but keeps its switch: the tunnel can also end on your router, or on another computer that forwards to this one. The warning goes away once the address answers. In the Docker image JClaw cannot see the host's WireGuard, so the card never shows the warning there.

With nginx, the rule on the server looks like this. Replace `10.0.0.2` with this machine's address on the tunnel, and `9000` with JClaw's port:

```nginx
location ^~ /api/webhooks/ {
    proxy_pass http://10.0.0.2:9000;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $remote_addr;
    proxy_set_header X-Forwarded-Proto https;
}
```

### Telegram

Click the **Telegram** card to open the per-bot binding list. Each binding is a Telegram bot token paired with the agent that bot runs as. Add as many bindings as you have bots. Disable a binding to silence a bot temporarily without losing its config.

You need:

- A bot token from Telegram's BotFather.
- Your numeric Telegram user id (**telegramUserId**). DM `@userinfobot`, and it replies with it. Save stays disabled until you fill this in.
- An [agent](/agents) you want this bot to run as.

The bot receives messages as soon as you save and enable the binding. When JClaw cannot connect a polling bot, at startup or after a save, the binding's card says since when it is offline and why. If the reason can pass, such as a network outage, the card adds **JClaw keeps trying to connect it.** JClaw then tries again by itself, first after 15 seconds and then less and less often, but at least every 5 minutes, until the bot works or you turn the binding off. If Telegram refuses the token, the card says **JClaw does not try again: check the bot's settings.** JClaw checks every polling bot's token every 5 minutes, and turns off a binding whose token Telegram refuses. Put the right token in with **Edit binding**, then turn the binding on again. With [Alerts](/guide#settings-alerts) on, JClaw also messages you about a bot that stays offline.

**Test** on a binding's card checks the token against Telegram at once. It reports **OK — connected as @**_bot username_, or Telegram's error. If JClaw itself refuses the test, or the test gets no answer, the card shows JClaw's reason, or the request and its status. For a webhook binding it also reports the pending-update count and the last webhook delivery error, if any. Telegram shows JClaw's [slash commands](/guide#chat) (`/new`, `/reset`, `/compact`, …) in its native autocomplete dropdown automatically.

While an agent works on a reply, the bot's reply message lists the tools it has finished using: "Working…", then one tool name a line, the last eight. The reply's first words replace the list. It shows only the names, never what a tool was given or what it found. If the turn ends with no reply, because it was stopped, failed, or handed its work to a helper, the message is deleted.

An agent can ask the person it is answering to confirm something before it goes ahead, such as a booking, with **✓ Yes** and **✕ No** buttons (the `confirmation_request` tool). Only that person's tap answers it, and in your own chat that is you. In a group the question starts with their name, and anyone else who taps is told it was not asked of them. Once answered, the question is deleted from a private chat, and in a group it stays with the answer under it. No answer counts as No, and the question then says so. The question waits as long as `telegram.approval.timeout-seconds` says (5 minutes by default, see [Tool Approvals](/guide#settings-tool-approvals)), but in a group no more than 2 minutes, because the group's other messages wait in line meanwhile. Their Yes is theirs alone: it never approves a tool that needs your approval. Where inline keyboards are turned off, the agent is told to ask in its reply instead.

To use the bot in a group, add it to the group. The Main Agent's bot can join a group but ignores every message there (see [Who a bot answers](/guide#conversations-and-channels-who-a-bot-answers)), so use a custom agent's bot there. Telegram turns on a bot's privacy mode by default. In privacy mode, a group message reaches the bot only when it replies to one of the bot's messages or is a command: an @mention or a wake word never arrives. To have the bot answer @mentions and wake words, do one of these:

- Make the bot an admin of the group. It needs no admin rights: you can switch every right off.
- Or turn privacy mode off in BotFather with `/setprivacy`. Telegram applies this only to groups the bot joins afterwards, so remove the bot from the group and add it again.

Each binding also picks a **transport**: **Polling** (the default; JClaw pulls updates from Telegram, so nothing to expose) or **Webhook**, which needs an HTTPS **Public URL**. The URL comes pre-filled from whichever **Public access** card is on, or from the page's own origin when that is already public. The webhook path is fixed: `/api/webhooks/telegram/{bindingId}`. The secret is generated for you and checked from Telegram's `X-Telegram-Bot-Api-Secret-Token` header. So the base URL is the only part you enter.

Below the bindings, **Channel defaults** set how every Telegram binding behaves:

- whether replies quote the message being answered, and whether link previews appear
- the 👀 / ✅ / ❌ progress reaction
- delivery-failure notices and their cooldown
- which message reactions the agent hears about. In a private chat, only the binding owner's reactions reach it, whatever this is set to.
- how long pastes and forwarded bursts are joined into one turn
- group-chat wake words, and where inline keyboards work
- which message actions the agent may take: reply, edit, delete, react, poll, and pin. Pinning starts off, because it changes the chat for everyone. The rest start on.

A binding's own reply mode, error reply policy, and notifier cooldown override the matching default. Changes apply from the next message.

### Slack

Click the **Slack** card to open its per-app binding list, then **+ New binding**. Each binding pairs one Slack app with the agent it runs as, so multiple Slack apps can coexist (one per agent):

- **botToken**: your Slack app's bot token (`xoxb-…`).
- **signingSecret**: the signing secret from your Slack app's Basic Information page (Events API transport).
- **agent**: the [agent](/agents) this Slack app routes to (required).
- **owner user id**: your Slack member id (`U…`). It is required when the agent is the Main Agent. When set, the bot is private to you (DMs, and channels where you @mention it; the Main Agent's bot answers only your DMs and your replies in the thread under a post JClaw delivered), and you approve its dangerous-tool requests. When blank, anyone can DM or @mention it. In that case, `/subagent`, `/prompt`, `/btw`, `/side`, and the `/model` switch are refused to everyone, you included.

The binding's **transport** decides how messages reach JClaw. **Events API** (the default) is a webhook: it needs the signing secret and an HTTPS **Public URL** for the app's Request URL. The **Public URL** comes pre-filled from whichever **Public access** card is on, or from the page's own origin when that is already public. Slack tries an event JClaw does not answer three more times, over about five minutes, and then drops it, so a message sent while the computer running JClaw is asleep or offline for longer than that never arrives. **Socket Mode** opens a WebSocket from JClaw instead: no public URL and no signing secret, just the app-level **appToken** (`xapp-…`).

The transport must match the **Socket Mode** switch in the Slack app's own settings (**Settings → Socket Mode**): off for **Events API**, on for **Socket Mode**. Slack sends events only one way at a time, so when the two don't match, no message reaches JClaw. **Test** does not show this, because it checks only the bot token. Changing a saved binding's transport changes nothing in the Slack app, so the form lists what to change there:

- To **Events API**: turn Socket Mode off, paste the binding's two Request URLs into **Event Subscriptions** and **Interactivity & Shortcuts**, and check that **signingSecret** matches the Signing Secret under **Basic Information → App Credentials**.
- To **Socket Mode**: turn Socket Mode on, and give the binding an **appToken** with the `connections:write` scope (**Basic Information → App-Level Tokens**).

Save and toggle **Enabled** on; the bot serves immediately. When JClaw cannot open a Socket Mode connection, the binding's card says since when the bot is offline and why, and JClaw tries again by itself, as for a [Telegram](/guide#conversations-and-channels-telegram) bot. It does not try again when Slack refuses the app, for example because its **appToken** is wrong or was revoked.

**Test** on the binding's card checks the bot token against Slack (`auth.test`). It reports **OK — connected as** the bot user id and workspace, or Slack's error. When the token passes, **Test** also checks that the app has the `users:read` scope, which the Queue needs to show who sent a waiting message, and says so when it is missing: add `users:read` under **OAuth & Permissions → Bot Token Scopes**, then reinstall the app to the workspace, because Slack grants a new scope only when the app is reinstalled. If JClaw itself refuses the test, or the test gets no answer, the card shows JClaw's reason, or the request and its status. A pass also fills in the card's **Bot user**.

### WhatsApp

Cloud-API integration uses Meta's WhatsApp Business Platform. Like Slack and Telegram, it works per binding. Click the **WhatsApp** card, then **+ New binding** (one number per agent; multiple numbers can coexist). Each Cloud-API binding needs:

- **phoneNumberId**: from the WhatsApp Business Platform.
- **accessToken**: a long-lived access token for the same number.
- **appSecret**: your Meta app's secret.
- **verifyToken**: any string you choose. You paste the same string into Meta's webhook config, so JClaw can verify incoming traffic.
- **agent**: the [agent](/agents) this number routes to (required). It cannot be the Main Agent: picking it switches the form to WhatsApp-Web.

Save, enable, and point Meta's webhook at JClaw, per the WhatsApp Cloud API docs. The form shows the **Callback URL** to paste into your Meta app: the address of whichever **Public access** card is on, followed by `/api/webhooks/whatsapp`.

Meta delivers a number's messages only when your Meta app is subscribed to that number's WhatsApp Business Account. A binding can pass the credential check and Meta's webhook verification, and still receive nothing without that subscription. Each enabled Cloud-API binding's card checks this when the page loads and after the list refreshes. When the app is not subscribed, the card warns that Meta will not deliver the number's messages and names the account id. **Subscribe** subscribes the app to it. To subscribe, the access token needs the `whatsapp_business_management` permission. If Meta refuses, the card shows Meta's message. JClaw never subscribes on its own. If the check cannot run, the card shows why in one muted line.

When Meta refuses a reply or reports it was not delivered, the binding's card shows a warning for 24 hours that says how long ago it happened. It shows Meta's error code and title when Meta gave them. Each failed delivery is also recorded as a warning under `channel` in the event log. The common cause is error 131042, a problem with the WhatsApp Business Account's payment method: Meta stops delivering replies for an account past its free allowance with no payment method. JClaw does not retry the reply or tell the customer. Only a send Meta refuses immediately because the 24-hour window closed stays off the card (see below).

Meta charges for replies sent inside the 24-hour window beyond 1,000 free replies per business number per calendar month. Each enabled Cloud-API binding's card shows a bar such as "412 of 1,000 free replies this month". It turns amber from 800. Past the allowance, it is full and reads, for example, "1,240 replies this month, 240 billed". The figures are Meta's own. JClaw reads them from Meta's pricing analytics each time the page loads; it does not count them itself, so they may lag recent replies. The month is the calendar month in UTC. If Meta's figure cannot be read, the card shows why in one muted line. The bar needs the number's display number. JClaw records it when it verifies the binding's credentials.

A Cloud-API binding takes two optional extras: a pre-approved **messaging template** (name + language), used for replies sent outside WhatsApp's 24-hour window, and a **default recipient** (an E.164 number) the agent sends to proactively when a send names no recipient and there is no live conversation peer. To remove the **templateName**, the **templateLanguage** or the **default recipient** from a saved binding, clear that field in **Edit binding** and save. The binding's **transport** is **Cloud API (official)** by default. It can instead be **WhatsApp-Web (unofficial)**, a QR-paired session through the Cobalt bridge that needs no Cloud-API credentials at all. On WhatsApp-Web, proactive sends go to the owner number when one is set, and otherwise to the paired number itself.

The form warns you before you save a WhatsApp-Web binding: the client is unofficial, and numbers get banned, so use a dedicated secondary number. To link it, save and enable the binding, then click **Pair** on its card. On the phone, open WhatsApp → Settings → Linked Devices → Link a Device and scan the code. The code refreshes every few seconds until you scan it, and the panel shows **Connected ✓** once the session is paired. If WhatsApp sends no code within 20 seconds, JClaw reconnects once. If that gets no code either, the panel says **WhatsApp sent no pairing code**, and JClaw stops trying: WhatsApp may be limiting new connections for a while. Close the panel, wait a few minutes, and click **Pair** again, which starts a new pairing. The account that scanned is the bot's own number, not its owner, and its own messages are ignored. To restrict direct messages to you, set the WhatsApp-Web binding's optional **owner number** (E.164, for example `+15551234567`) to your own phone. Without one, anyone may message the bot directly, except on a Main Agent binding (see the table below). The QR code is drawn in your browser. The pairing string is never sent to an outside service.

Replies are converted from the agent's Markdown to WhatsApp formatting on both transports: bold, italics, strikethrough, code, lists, and quotes use WhatsApp's own markers, and a heading becomes a bold line. WhatsApp has no table or link syntax. So a table arrives as one line per row, each cell labeled with its column header, and a link shows its address after its text.

If JClaw cannot download a picture, voice note, video or document someone sends, the agent is told that the file was sent but could not be downloaded, along with any caption. The agent can then ask the sender to send it again. JClaw takes files up to 20 MB: for a larger file, the agent is told it is too large, so it tells the sender that instead of asking for the same file again. If the agent could not use that kind of file even once downloaded, because its switches for it are off or it has no tool that opens files, it is told that instead, so it tells the sender it cannot use such files. JClaw sends the sender no message of its own.

WhatsApp has no **Test** button. Instead, saving a Cloud-API binding checks its credentials with Meta and refuses ones that fail. The card then shows **Verified** with Meta's business name and number. A Cloud-API binding needs a **phoneNumberId** and an **accessToken** when you create it and in **Edit binding**, also when you switch a saved binding to **Cloud API (official)**. In **Edit binding**, the **phoneNumberId** field shows the saved one, and a blank **accessToken** keeps the saved token. Until both are there, **Save** stays off, and the line beside it says which one is missing, for example "Enter an accessToken to save." When you switch a binding to the Cloud API, JClaw checks them with Meta again before saving, so a token that has been revoked is refused.

When Meta refuses a Cloud-API reply because the 24-hour window closed (its error 131047), JClaw does not retry it. The refusal is logged at `INFO` under `channel`. It says whether the binding has a template and what to do next.

### Who a bot answers

Each binding decides who reaches its agent. Any other message is dropped without a reply.

| Binding | Direct messages | Groups and channels |
|---|---|---|
| Telegram | Only the owner (**telegramUserId**). | On a Main Agent binding, no one. Otherwise, any member who addresses the bot: an @mention, a reply to one of its messages, or a wake word (**mentionPatterns** in **Channel defaults**). Telegram sends the bot @mentions and wake words only when the bot is an admin of the group or its privacy mode is off (see [Telegram](/guide#conversations-and-channels-telegram)); otherwise only a reply to one of its messages reaches it. |
| Slack, owner user id set | Only the owner. | Only the owner, with an @mention; on a Main Agent binding, only the owner's reply in the thread of a post JClaw delivered. |
| Slack, no owner | Anyone in the workspace, except on a Main Agent binding. That binding answers no one until an owner is set. | Any member, with an @mention; on a Main Agent binding, no one. |
| WhatsApp Cloud API | Anyone, except on a Main Agent binding, which answers no one. | None; the Cloud API has no groups. |
| WhatsApp-Web, owner number set | Only the owner. | Any member who @mentions the bot; on a Main Agent binding, no one. |
| WhatsApp-Web, no owner | Anyone, except on a Main Agent binding. That binding answers no direct message until an owner is set. | Any member who @mentions the bot; on a Main Agent binding, no one. |

The Main Agent ignores groups. Its bot can still be added to one, but on every channel it answers only your own direct messages, never a group or channel message, not even yours, and never a reaction in a group. The one exception is on Slack: your own reply in the thread of a post JClaw delivered into a channel, such as a task result, is answered, and anyone else's is not. It posts nothing in the group to say so: each message it ignores is logged under `channel` in the event log. It cannot use the WhatsApp Cloud API either, because the Cloud API cannot tell your messages from anyone else's: the WhatsApp page offers the Main Agent only WhatsApp-Web. A Cloud API binding it had before this rule answers no one, and its card says so, until you switch it to WhatsApp-Web or give it to another agent. Custom agents keep groups and the Cloud API.

On Slack, a reply in the thread of a post the bot itself delivered, such as a task result, counts as an @mention of that bot, and of no other bot in the channel (see [Sending a message](/guide#chat-sending-a-message)). Wake words are Telegram only.

Being answered is not being trusted. A turn is yours (it can spend a standing approval granted with **✓ Always** and use `/subagent`, `/prompt`, `/btw`, `/side`, and the `/model` switch) only when its sender is the binding's owner: on Telegram, on a Slack binding with an owner set, or on a WhatsApp-Web binding with an owner number set, a message from that number. Everyone else the bot answers is a guest. Their dangerous-tool requests wait for your approval or fall to the [off-channel policy](/guide#settings-tool-approvals), and those commands are refused. On WhatsApp, a message from the owner number is yours, in a group too. Every other number is a guest, and so is every sender on the Cloud API, which has no owner number. On Telegram, only the owner's taps on an inline keyboard count, except a Yes or No the agent asked of someone else (see [Telegram](/guide#conversations-and-channels-telegram)), which only that person's tap answers.

## How channels and conversations connect

When a message arrives over an external channel, JClaw:

1. Looks up the channel + peer (the chat the message came from) to find or create a conversation.
2. Routes the message to the binding's agent.
3. Streams the reply back over the same channel.

If the turn fails, the person on the channel gets a generic reply: the message could not be answered, nothing on their side, try again later. It says nothing about your provider or setup. What broke, and how to fix it, goes to the [Logs](/logs). Only the web chat, whose reader is you, shows the full explanation.

To stop a reply while it is being written, open the conversation in [Chat](/chat) and click **Stop generating**, or type `/stop` there. Either one stops only the reply on screen: if that reply has already finished, the next message is not stopped, and `/stop` answers "Nothing to stop." The person on Telegram or Slack keeps the part of the reply they already see, then gets "This reply was stopped." WhatsApp shows a reply only once it is done, so there they get just that line. The messages they sent while the reply ran are not dropped: the next one runs once the notice is sent, so the notice always arrives before its answer. A reply that was already saved is not stopped: it is still sent in full, no notice follows, `/stop` answers "Nothing to stop.", and the next message runs once the whole reply has arrived. The person can stop a reply too, by sending `/stop` (`!stop` on Slack): the reply stops, the bot answers "Stopped.", and their next message runs. In a group or channel the binding's owner stops any reply, and another member stops only the reply to their own message. For a reply to someone else's message they get "In group chats, you can only stop a reply to your own message.", and the reply keeps going. A Slack binding with no owner set has no owner, so every member counts as another member there.

A message sent while a reply runs waits in line, except on Telegram and Slack, where a new message stops the reply to its sender's last one and is answered next. The cut-off reply is deleted, with no notice, and the answer has read every message. In a group or a Slack channel that applies only to the sender's own reply; another member's message waits. On Slack the new message must also be in the same thread, since every thread of a channel shares one conversation. `/interrupt off` (`!interrupt off` on Slack) makes new messages wait too (see [Slash commands](/guide#chat-slash-commands)). On WhatsApp and everywhere else, a new message waits. On Telegram, Slack and WhatsApp a reply ends only once every message of it, its files included, has reached the chat, so the next answer never lands in the middle of it. The one exception is a picture on Telegram, which comes both as a photo and as a full-quality file: if the file takes more than a minute to upload, the next answer can arrive before it. When the reply ends, on Telegram, Slack and WhatsApp the front sender's waiting messages in a row run together as one turn and get one reply. On Slack only those from one thread run together, so each thread's answer lands in that thread. That answer, like the one to a message that cut a reply off, shows as an answer given at once does: with the typing cue, and on Telegram and Slack with the tools it uses and its text as it is written. Only a message kept through a restart gets its answer whole, once it is written. A message from anyone else, such as you typing in Chat or another member of a group, starts the next turn, so a turn never mixes senders. In Chat and in voice each waiting message runs as its own turn. To cut in on a channel, send `/stop`.

In a one-to-one chat, the person can see the messages they sent while a reply ran by sending `/queue` (`!queue` on Slack): the bot lists them in the order they will be answered, or answers "Nothing is waiting." `/queue clear` drops them, and the bot says how many, for example "Dropped 2 waiting messages." The reply that is running keeps going. In a group or channel, `/queue` lists and drops only the messages the sender sent, so no member can see or drop another member's. Messages restored after a restart from before senders were recorded belong to no member, and only Chat can clear them.

The end result: each chat, whether a direct message or a group or channel the bot is in, has one persistent thread with the agent. You see all of it consolidated in [Conversations](/conversations) and [Chat](/chat).

:::tip Test in the web app first
A new agent is much easier to iterate on inside [Chat](/chat) than over Telegram or Slack. Get the system prompt and tools right in-app. Then bind a bot to it once you are happy.
:::

:::note Peer scoping
Conversations are kept per chat, not per person. A direct message gets its own thread. Everyone in a group or channel shares that chat's thread, on Telegram, Slack, and WhatsApp alike. Who may start a turn is covered in [Who a bot answers](/guide#conversations-and-channels-who-a-bot-answers).
:::

## Where to go next

Now you have covered live and external chat. The next layers cover *what happens outside of a chat turn*: work that runs in parallel, work that runs on a schedule, and pure nudges:

- [Subagents](/guide#subagents): fan out child agents from inside a conversation.
- [Tasks](/guide#tasks): schedule background work an agent works out at fire time.
- [Reminders](/guide#reminders): schedule pre-written nudges that skip the LLM.
- [Subagents, Tasks, or Reminders?](/guide#subagents-tasks-reminders): a side-by-side comparison.