# Chat

[Chat](/chat) is the core loop. You pick an agent, send messages, and watch the agent think, call tools, and reply. Every other capability in JClaw layers on top of this page: channels, scheduled work, subagents, external tools.

This section covers Chat on its own. The rest of the guide is how to bend it.

## The layout

The Chat page has three regions:

- **Header**: the **Agent:** dropdown on the left, the model picker in the middle, and the context meter on the right.
- **Message rail**: the active conversation: your messages, the agent's replies, tool calls, and inline reasoning when the model supports it.
- **Composer**: at the bottom, where you type, attach, and send.

The context meter appears once a conversation has started. It shows how much of the conversation the agent rereads each time it answers, as `used / limit` over a small bar. The limit is the size at which JClaw summarizes the oldest messages to make room, set in [Settings → Chat](/guide#settings-chat). When the model has no such point, the limit is its whole context window. The bar turns amber at 80% and red when the conversation comes near the model's own window, where the oldest messages are cut instead of summarized. While a reply is still running, the meter moves each time the agent calls the model, so you can watch it fill up.

A summary keeps the newest messages as they are, up to about 30% of the summary point, and summarizes the older ones before them, tool calls and results included. There is no minimum number of messages, so a short chat of long messages can be summarized too. **/compact** keeps less, about 10%. A summary JClaw makes on its own usually runs just after a reply. A **Conversation compacted** card then shows above the composer for a few seconds, saying how many messages it summarized, and the meter says the next reply starts from the shorter conversation.

Each summary the agent reads shows in the conversation as a dashed divider after the last message it covers, for example **Summary 2 · 24 earlier messages summarized**. The agent reads that summary instead of the earlier messages it covers. An agent with `conversation_search` on can still search those messages by keyword. In a chat only you read (Chat, voice, and your own Telegram or Slack direct messages), the agent also sees your newest summarized messages beside the summary, in your own words. The divider stays when you reload the page. Click it to read the summary on the conversation's details page (see [Conversations & Channels](/guide#conversations-and-channels)). A summary of messages older than the ones shown appears once **Load earlier messages** brings them in.

Hover the meter for **Conversation memory**: how full it is, as a number and a bar, and a sentence saying what that means, then **Model's limit** (the model's whole window, when the limit is a summary point) and **Summarized so far** (how many times older messages were summarized). Under **So far in this conversation** come **Your messages**, **Replies**, **All saved messages** (tool results included), **Tokens processed** (every reread added up, which is how providers bill) and **Cost** (when the model has pricing). Tokens are word pieces: 100 tokens is about 75 English words.

Closing or refreshing the page is safe. Your conversation history is server-side. A reply that is still running keeps going when you close the tab, reload it, switch to another conversation, or start a new one. Only a stop ends it: **Stop generating**, or `/stop` typed in web chat. Open the conversation again and the reply shows: what it has written so far, then the rest as it comes. To reopen an earlier thread, click its row on [Conversations](/conversations).

## Picking an agent

The **Agent:** dropdown in the header lists the agents on the [Agents](/agents) page (subagents aside), starting on the Main Agent. With only one agent, it shows that agent's name instead. The composer at the bottom always sends to the currently selected agent.

A skill switched on for the agent is not offered to it while a secret or setting the skill needs has no value. A **Needs values** notice above the conversation then names each such skill and what it needs, as in "gamma-presenter isn't offered to this agent until it has GAMMA_API_KEY". **Open Secrets panel** opens the [Skills](/skills) page at that skill on this agent, with its Secrets panel in view (see [Secrets](/guide#skills-tools-mcp-secrets)). A value that another skill of the agent holds is named with that skill, and **Open** with that skill's name opens it instead. "set in radarr, which is switched off" means switch radarr on, rather than adding the value again. "set in radarr, which is not offered right now (a tool it needs is off)" means switch on the tool radarr needs. The agent is told the same names on every turn you start, so when you ask it for something such a skill does, it can say what is missing and where to add it. It is told the names only, never a value. A turn someone else starts, such as a guest's message on Telegram or WhatsApp, is not told.

If you do not have any agents yet, [Agents](/guide#agents) is the next stop. Come back when you do.

## Sending a message

Type and press <kbd>Enter</kbd> to send. <kbd>Shift</kbd>+<kbd>Enter</kbd> inserts a newline without sending.

The reply streams in real time. Under it, **Generating…** and a timer show how long the turn has run. Chat keeps the newest text in view. If you scroll up to read, even a little, it leaves you where you are, and a **Jump to latest** button shows at the bottom of the conversation. Click it, send a message, or scroll back to the bottom, and Chat follows the newest text again.

The message box stays open while the agent works, with **Send** beside **Stop generating** (the red square). A message you send during a turn waits in line: it shows under the reply with a **Queued** label and its place in line, for example "Queued, position 1", and runs when the turn ends. Every open tab of the conversation shows the queued messages at once, and after a reload too. They are kept through a restart, and run once JClaw is back, in the order you sent them.

Click **Stop generating** to end the turn. Stop stops only the reply you see: if that reply has already finished, nothing is stopped, and what runs next is left alone. In a web conversation, the part of the reply you already see stays, followed by "(Stopped by the user before finishing this reply.)", and it looks the same after a reload. The agent sees that part too, so it knows where it was stopped. If nothing was written yet, the reply shows "(stopped before any response)". If you stop a turn so early that its message has not been saved yet, the message is dropped: it does not stay in the conversation, and the agent never answers it. Stop keeps the queue: the next queued message runs, then the one after it, in the order they were sent. Each runs as its own turn here. On a Telegram, Slack or WhatsApp conversation one sender's waiting messages in a row run together as one turn instead, and get one reply. To drop the queued messages, type `/queue clear` (see [Slash commands](/guide#chat-slash-commands)). A voice conversation is different: there Stop also drops the messages queued behind it, and voice mode listens again at once, so you say again what you still want answered. While any are queued, the button says so in words, for example **Stop and drop 2 queued**. The count includes a subagent result waiting to wake the agent, which has no **Queued** row, so the button can say **Stop and drop 1 queued** with no queued message on screen. In every other conversation the button always says **Stop generating**.

Every turn in the open conversation shows here as it runs, not only the ones you send from this tab: a message you sent from another tab, the agent picking up again after a subagent it waited for with `subagent_yield`, a message that waited in the queue, a message sent through the API, or a Telegram, Slack or WhatsApp message in a conversation you opened with **Open in Chat** (see [Conversations & Channels](/guide#conversations-and-channels)). The pick-up after `subagent_yield`, a message that waited in the queue, and a message sent through the API show their progress and tool calls as they run, and their reply when it is done. **Stop generating** shows on every turn of a web conversation: one sent from any tab, a message that waited in the queue, the pick-up after `subagent_yield`, and a message sent through the API. A message sent through the API that you stop answers the API call with "(Stopped by the user before replying.)". It also shows on every turn of a Telegram, Slack, WhatsApp or voice conversation. The person on Telegram or Slack keeps the part of the reply they already see, then gets "This reply was stopped." WhatsApp shows a reply only once it is done, so there they get just that line. Here in Chat, a stopped Telegram, Slack or WhatsApp reply then shows "(stopped before any response)", even when the person saw part of it: JClaw keeps the text of a stopped reply only in a web conversation. A reply the agent had already saved when you clicked Stop is still sent, with no notice. A voice reply stops speaking, and voice mode listens again. If you stop the turn in which the agent starts waiting for a subagent with `subagent_yield`, that subagent run is killed too, so it never wakes the conversation later. If the page knows a turn is running but cannot show it yet, **Working…** shows under the messages until it can.

Replies render as Markdown, and math the model writes in TeX is typeset with KaTeX: `$…$` and `\(…\)` inline, `$$…$$` and `\[…\]` as a display equation. The equation scrolls inside the bubble when it is too wide. A dollar amount in prose stays text: `$` opens math only when a non-space follows it, and closes only after a non-space and before anything but a digit. So "$5 and $10" is left alone. Malformed TeX shows as an inline error rather than breaking the reply.

Ask for a Lewis structure and the model writes a fenced code block with the language hint `lewis` holding one SMILES string. The chat draws it as an electron-dot structure, with every atom labeled and its lone pairs and radicals marked. Rings must be in Kekulé form (`C1=CC=CC=C1`, not `c1ccccc1`), and only main-group elements are drawn. The block shows as code until the drawing has loaded. A SMILES that cannot be drawn keeps its code block, with a one-line reason under it.

For a 3D model of a molecule or crystal, the model writes a fenced block with the language hint `structure`. The hint can optionally be followed by a format (`cif`, `pdb`, `sdf`, `mol`, `xyz`, or `mol2`) and a caption (`structure cif Sodium formate`). The body is either the structure text, up to 500,000 characters, or one path to a structure file in the agent's workspace, whose extension names the format. With no format named, the chat recognizes it from the text. The 3D view replaces the code block once the reply is complete. Drag to rotate, and switch between **Ball & stick** and **Space-filling**. A crystal adds **1×1×1** to **3×3×3** cell repeats (a repeat over 20,000 atoms is disabled) and a **Unit cell** box. **Coordination polyhedra** appears where the structure has them. A file-backed structure links the file for download. At most four views are live at once; an older one folds to a **Show 3D view** button. A block that cannot be read keeps its code block, with the reason under it.

When a chart, a stepped diagram or a slider would explain more than prose, the model writes a fenced block with the language hint `visual` holding one JSON description of the figure. The chat draws it in place of the code block once the reply is complete; while the reply is still streaming, the figure says "The visual appears when the reply is complete." There are three kinds. A **chart** draws up to six line, bar or scatter series, each with its own line pattern or marker as well as its color, and a legend naming them. A **diagram** draws boxes and arrows as a flow, a tree or a cycle; one with steps adds **Previous**, **Play** and **Next** buttons and a list of steps, and choosing a step highlights the boxes it is about and shows what it says. **Play** moves on every 2.5 seconds and stops at the last step. An **explore** figure has a slider for each value you can change, and the curve redraws as you move it. Every figure has a **Data** section that opens a table of its numbers. A block over 20,000 characters, or one that cannot be read, keeps its code block, with the reason under it. With reduced motion turned on in your system, nothing animates and **Play** is off, but the step buttons still work. To turn visuals off, clear **Draw visuals in chat** in [Settings](/settings); the block then shows as JSON, and the model is no longer told it can write one.

A link to a YouTube video in a reply gets a player under it once the reply is complete. The player shows the video's picture with a play button: click it, and the video plays in the chat. A link with a start time, such as `?t=90`, starts the video there. A video linked twice gets one player. A link in a table, and a link in a message you type, stay plain links.

If a turn fails, the reply says so in three parts: **What broke**, **What to check**, and **How to retry**. When the provider refused the call (a rejected key, an exhausted balance), the reply names the provider and model. The raw detail is in [Logs](/logs).

A reply the model cut off at its output-token limit ends with an amber **Reply was truncated by the model** marker, so the partial text is not mistaken for a complete answer. A subagent's announce card carries the same marker when the child's reply was cut off.

If you regret a message, hover over it. You will see **Copy to clipboard**, **Reply**, **Edit & resubmit**, and **Delete message** controls. Editing rewinds the conversation to that point and re-runs it from the edited text. A reply has **Copy to clipboard**, **Reply**, **Regenerate response**, and **Delete message** on hover. Regenerating removes that reply and the message it answered, then sends your message again for a fresh answer. **Reply** quotes that message above the composer for your next one. The agent receives the quoted text ahead of yours, so it knows what you are answering. A slash command is never quoted, and a quote keeps its first 16,000 characters.

Replying on a channel does the same. On Telegram, a reply to any message, or a quote of part of one, brings its text into the turn. For a media message with no caption, it brings the message's kind instead. In both cases, it names who wrote the message. Slack and WhatsApp send only the replied-to message's id, so there the quote carries text only for a message JClaw sent outside a conversation, such as a task result or a message the agent sent with the `message` tool. On WhatsApp, that means a reply that quotes one. On Slack, it means the first reply in its thread (later replies find it in the conversation already). A Slack thread reply under such a post reaches the bot without an @mention.

To start over, click **New conversation** (the pencil-and-square icon in the composer footer). The page clears for a fresh thread; the previous one stays saved.

To hear a reply, hover it and click the **speaker icon**. Text-to-speech streams the answer aloud sentence by sentence, using the engine you pick in [Settings → Speech](/guide#settings-speech).

## The outline

A long conversation gets an outline on the left of the messages. It appears once the conversation holds 20 of your messages, or once its messages fill three screens. After it has shown once, it stays for that conversation in this browser, even if you delete messages. A short conversation has none.

The outline lists every message you sent under **Latest (not yet summarized)**, as its first line of text and the time you sent it. Under that heading, a line gives the days the messages cover and the conversation's rows, for example "4–5 Dec · 1–161". A time shows the date only when it falls after that first day, for example "5 Dec, 9:12 am". A message of files alone shows as its count, for example "2 attachments". A message that waited in the queue shows when you sent it. Times are in the time zone set in [Settings](/guide#settings-timezone). While a reply runs, **Reply in progress** shows under the heading. The heading stays at the top of the outline as its lines scroll.

Hover a line, or reach it with the keyboard, to see the message itself, its full date and time, and its row. A message that waited in the queue a minute or more adds when it ran, for example "Queued until 9:46 am". Click a line, or press <kbd>Enter</kbd>, to go to that message: Chat loads the older messages it needs, puts the message at the top, and highlights it for a moment. The **Latest (not yet summarized)** heading and **Beginning** go to the first message the same way. **End** goes to the newest one, and Chat follows new replies again. As you scroll, the outline marks the message you are reading.

<kbd>Tab</kbd> reaches the list of messages once. **Beginning**, **End** and **Hide outline** each have their own <kbd>Tab</kbd> stop. In the list, the arrow keys move between lines, <kbd>Home</kbd> and <kbd>End</kbd> go to the first and last, and <kbd>Escape</kbd> hides a preview.

**Hide outline**, at the top of the **Outline** panel, hides it, and **Show outline**, the button at the left of the header, brings it back. This browser remembers the choice. On a narrow window, the outline opens over the conversation instead, and <kbd>Escape</kbd> closes it. When the **Activity** panel needs the room, the outline shrinks to a narrow column with **Beginning**, **End** and one mark for Latest. **Expand outline** at its top opens the full outline.

## Model and thinking for this conversation

The model picker in the header and the **Think** pill in the composer change the conversation you are in, never the agent. The agent's default provider, model, and thinking mode live on the [Agents](/guide#agents) page, and every new conversation starts from them. A pick here is an override scoped to one conversation, the same as `/model` and `/think` on Telegram, Slack, and WhatsApp. On those channels, only the binding's owner may change the model (see [Slash commands](/guide#chat-slash-commands)).

- On a fresh chat, the header shows the agent's defaults. Pick a different model or change Think, and the picks are held until your first message, which starts the conversation with them applied.
- With a conversation open, a pick takes effect on the next turn of that conversation.
- Nothing on the page flags that a conversation is off the agent's defaults; the header simply shows what is in force. To drop picks made on a fresh chat before sending, reload the page. To put an open conversation back on the defaults, use `/model reset` and `/think reset`.
- A pick the server refuses (a model the provider no longer lists, a level the model does not offer) shows its reason in the composer, where attachment errors appear, rather than failing silently.
- Once the [Model Router](/guide#settings-model-router) lists a model for its Chat class, the picker also offers **Auto (best value)**. Each turn goes to the model the router picks for that prompt, at a reasoning effort it picks too, unless you set a Think level on the conversation, which still wins. Every routed reply carries a badge such as `Auto · Coding → <model> · medium effort`, flagged **failover** when the first choice failed and its fallback answered, or **budget** when it moved to a lighter model to save subscription credit. Hover it for the router's reason. On Auto, the composer's capability pills, Think included, describe the model the latest routed reply named, so a fresh Auto conversation shows none until its first reply.

Switching to a model that does not offer the current thinking level turns thinking off for the conversation. It does not send a level the model would reject.

A model declared unable to call tools, whether by its provider or by clearing **Can call tools** on it in [Settings → LLM Providers](/settings), carries a **no tools** tag in the model picker. Pick one for an agent that has tools or skills, and a **No tools** notice above the conversation says the model cannot call tools, so the agent's tools and skills are unavailable in this conversation until you pick a tool-capable model. A model with no declared capability counts as tool-capable.

## Attachments

Click the paperclip in the composer to attach files. JClaw supports:

- **Images**: sent natively to vision-capable models. Models without vision get a brief textual description **if** an Image Captioning backend is configured (cloud, or a local Ollama VLM; see [Settings → Image Captioning](/guide#settings-image-captioning)). Otherwise they receive a "description unavailable" note.
- **Documents**: PDFs and other text-extractable formats are parsed and inlined into the prompt. Scanned PDFs get OCR'd first (see [Settings → OCR](/guide#settings-ocr)).
- **Voice notes**: recorded directly in the composer (microphone button) or attached. Audio-capable models receive the audio. Other models receive a transcript (see [Settings → Transcription](/guide#settings-transcription)).
- **Video**: clips attached in the composer. Models that support video natively watch the clip directly. Otherwise JClaw interprets it for them: a dedicated video-interpretation model summarizes the clip. Failing that, frames are sampled and sent to a vision model as images, or captioned into a timestamped text summary for text-only models. Tune the sampling in [Settings → Video Interpretation](/guide#settings-video-interpretation).

**Vision**, **Audio**, and **Video** capability pills appear in the composer footer only when the active model advertises that input natively. They let you tell at a glance whether the model will see the file, or just a transcript, description, or summary. Beside them, on reasoning-capable models, the **Think** pill toggles thinking for this conversation and opens the reasoning-level picker. See [Model and thinking for this conversation](/guide#chat-model-and-thinking-for-this-conversation).

## Voice mode

For a hands-free spoken conversation, click **Voice mode** (the voice button near the composer; distinct from the "Record voice" mic, which just attaches a clip). JClaw listens continuously and detects when you have finished speaking. It sends your turn to the agent and **speaks the reply back** aloud, sentence by sentence. Start talking again to interrupt: playback stops, and your new turn takes over. If you speak while the agent is busy with something you did not start, such as picking up after a subagent it waited for, voice mode shows **Thinking…** until that is done, then answers you aloud. Start talking again to drop what you said and say something else. **Stop generating** on the voice conversation, in Chat in another tab, also stops the reply: playback stops and voice mode listens again. It reads replies with your [Settings → Speech](/guide#settings-speech) engine. A text-only model gets a local transcript of what you said, while an audio-capable model hears your voice directly.

## Slash commands

Type `/` at the start of a message to open the built-in commands. A menu opens listing every command with a one-line description. Keep typing to filter it, use the arrow keys to move, and press Enter or Tab to pick one. Then press Enter again to send. They work in the web composer and in any external channel ([Telegram](/guide#conversations-and-channels), Slack, WhatsApp). Telegram surfaces the same list in its native autocomplete dropdown. On Slack, type them with `!` instead of `/` (`!help`, `!model <provider>/<id>`), because Slack will not deliver `/` commands inside threads. `/prompt` is the one whose shape differs by channel. The web has a box to drop text into; other channels do not. So on those, it replies with the prompt for you to copy instead.

After you click **New conversation**, a command you type before your first message acts on that conversation, never on another one. `/model <provider>/<id>` and `/think <level>` set its model or thinking pick, as the model picker and the **Think** pill do, and `/model reset` and `/think reset` clear the pick. Your first message carries the pick. `/model` and `/think` show the model and thinking the conversation will use. `/reset` and `/compact` ask you to send a message first, `/usage` says nothing is used yet, and `/subagent` lists no subagent runs. `/stop` answers "No active conversation. Nothing to stop." and `/queue` answers "Nothing is waiting." `/btw` asks you to send a message first. `/new` starts a fresh conversation that keeps your picks.

On an external channel, `/subagent`, `/prompt`, `/btw`, and the `/model` forms that change the model (`/model <provider>/<id>`, `/model reset`) answer only the binding's owner: the Telegram user id on the binding, or the Slack binding's owner user id. Anyone else gets "Only the operator can use this command.", and that includes every WhatsApp sender and everyone on a Slack binding with no owner set. The other commands, plain `/model` and `/model status` included, work for everyone. In a Telegram or WhatsApp group, `/new`, `/reset`, `/compact` and `/think` also answer only the owner, because they change the one conversation every member shares; a Slack channel's members can run them. `/stop` and `/queue` act on the sender's own messages in every group and channel, as the table below says.

| Command | What it does |
|-------------------|---------------------------------------------------------------------------------------------------------------------------------|
| `/new` | Start a fresh conversation in a new thread. From a **New conversation**, the fresh one keeps the model and thinking picks you made there. |
| `/reset` | Clear the model's memory for the current conversation while keeping the thread. Before the first message of a **New conversation**, it asks you to send a message first. |
| `/compact` | Summarize older turns to free context. Optional focus hint: `/compact focus on the auth refactor`. Before the first message of a **New conversation**, it asks you to send a message first. |
| `/help` | Show the list of available commands. |
| `/model` | Show the current model and its capabilities. `/model <provider>/<id>` sets a per-conversation override. `/model reset` clears the override. Before the first message of a **New conversation**, `/model <provider>/<id>` sets that conversation's model pick, as the model picker does, `/model reset` clears it, and `/model` shows the model it will use. |
| `/think` | Show the reasoning effort in force for this conversation. `/think off`, `/think <level>` (one the model advertises) set a per-conversation override; `/think reset` clears it. The agent's default is untouched. Before the first message of a **New conversation**, `/think off` or `/think <level>` sets that conversation's thinking pick, as the **Think** pill does, `/think reset` clears it, and `/think` shows the level it will use. |
| `/usage` | Show how much of the model's context window the current conversation occupies. Before the first message of a **New conversation**, it says nothing is used yet. |
| `/stop` | Stop the current reply. In web chat it works like the **Stop generating** button: it ends the turn and the next queued message runs. On a voice conversation it drops the messages queued behind it instead. On a Telegram, Slack or WhatsApp conversation the person on the channel is told "This reply was stopped." In web chat it stops only the reply on screen: once that reply has finished, it answers "Nothing to stop." and leaves what runs next alone. Sent on Telegram, Slack or WhatsApp, it ends the turn and answers "Stopped." itself, and the next queued message runs. In a group or channel the binding's owner stops any reply, and another member stops only the reply to their own message: for a reply to someone else's message they get "In group chats, you can only stop a reply to your own message." and the reply keeps going. This works the same in Telegram and WhatsApp groups and in Slack channels, where a Slack binding with no owner set has no owner, so every member counts as another member. With nothing running it answers "Nothing to stop." On an app's conversation it answers "This turn can't be stopped.", and the app's reply keeps going. |
| `/queue` | List the messages waiting behind the running reply, in the order they will be answered, one line each. On a Telegram, Slack or WhatsApp conversation its first line adds "Messages one person sent in a row get a single reply:", because there those messages are answered together. With none waiting it answers "Nothing is waiting." `/queue clear` drops them and says how many, for example "Dropped 2 waiting messages."; the running reply keeps going. A dropped message never runs, not even after a restart. A subagent result waiting to wake the agent is not listed, counted or dropped. In web chat it shows the open conversation's queue, whatever its channel, and every open tab shows the emptied queue. The person on Telegram, Slack or WhatsApp is not told when a `/queue clear` typed in web chat drops their messages. On Telegram, Slack (`!queue`) and WhatsApp it shows the sender's own queue in a one-to-one chat. In a group or channel, on every one of those channels, it lists and drops only the messages the sender sent, so no member sees or drops another member's. Messages a restart restored from before senders were recorded belong to no member; only web chat can clear them. |
| `/btw` | Ask a side question without stopping the reply: `/btw what are you working on?`. The model answers from what the conversation holds so far, on the conversation's model, with no tools. It reads the conversation's text and tool results, but not the images or voice notes in it. In Chat, the question and its answer show in the **By the way** section of the **Activity** panel at the right, and never in the conversation. The copy button copies an answer as Markdown, and **Dismiss side answers** (the **×** on the section) clears them all, in every open tab. If a question can't be answered, the section says why and offers **Retry**. On a channel, the answer comes back under **Side answer**. If the model tries to use a tool anyway, nothing runs and the answer ends with "No tool ran: a side answer cannot use tools." Nothing is added to the conversation, so later replies never see the question or its answer, and a reply that is running keeps going. Each conversation keeps its last 20 side questions and answers, and each new side question sees them. **Side answers kept per chat** in [Settings → Chat](/guide#settings-chat) changes the 20 to any number from 1 to 50. They are kept in memory only: a restart, `/reset`, deleting the conversation, or a day without a side question clears them. A side question still being answered when you `/reset` gets no answer, because what it read is gone. Ask it again. A side answer's cost counts on the Dashboard's **Chat Cost** panel, under its conversation's channel. The **Cost** the context meter shows counts only the conversation's replies, so it leaves side answers out. `/btw` on its own explains how to ask. |
| `/subagent` | Inspect, kill, or read transcripts of subagent runs spawned from this conversation. See [Subagents](/guide#subagents). Before the first message of a **New conversation**, `/subagent` and `/subagent list` say there are no runs; `info`, `log` and `kill` still reach any run by its id. |
| `/prompt` | Search your [Prompts Library](/guide#prompts): `/prompt code review`. In the web composer the prompt's text drops straight into the box; on other channels JClaw replies with it so you can copy and edit it (for the binding's owner only). `/prompt` on its own lists what you have saved. |

:::tip /compact when context fills up
`/usage` shows how much of the context window a conversation is using. When it is near full, `/compact` summarizes the older parts and keeps the recent turns verbatim, so the agent can keep working without losing the thread. It keeps going until every older message is summarized, however many summary calls that takes, and its reply says how many messages it summarized, how many calls it made, and any messages it could not summarize. Pass a focus hint when you only care about a specific subtopic. The summarizer keeps that thread tight.

A long conversation is compacted by itself while you read a reply, so the summary is usually ready before your next message and nothing shows. A message sent while that summary is still being written goes without it and does not wait. Only a message that would not fit the model's context window waits for it. When such a message writes the summary itself, a card above the message box says so: it shows how many tokens are being compressed and a bar of the earlier messages summarized so far. `/compact` shows the same card. While earlier summaries are merged into one, the card says so, for example "Merging 2 earlier summaries into one", and the bar slides. The card ends when the command does, and its reply appears, even when the page lost the command's answer on the way. When it ends, the card shows the token count before and after, counted as the context meter counts them, how much was freed and how long it took, and clears itself after ten seconds. When no summary could be made, the card says **Summary not made** and why, and the oldest messages may be left out of what the agent reads so the message fits. When they are, an **Earlier messages left out** card above the message box says how many, until the next reply starts. Those messages are still saved, and the agent is told so. On Telegram and Slack, such a message shows a "Compacting this conversation" notice where the reply will appear, and the reply replaces it. WhatsApp can only show its typing indicator.
:::

## Tool calls and reasoning

When the agent decides to call a tool, you see a tool-call chip in its message. Click to expand it, then click a call to see the tool's response. Click again to collapse.

The first `browser` call on an install that has not yet fetched the browser shows a **Setting up the browser** progress bar under the reply while the one-time download runs. Later browser calls start straight away. [Settings → Browser](/guide#settings-browser) can run the same download ahead of time.

Reasoning-capable models (the ones that surface their internal thought before answering) render their reasoning in a separate, distinctively styled block above the final reply. Reasoning collapses by default. Click to expand. You can copy the reasoning text on its own.

Tool results are kept in full in the conversation history. What the model sees is smaller, in two steps.

- **Within a turn.** The model reads each result whole once, in the round after the tool runs. From the next round on, an agent with [Content Compression](/guide#agents) on sees a shorter view of a large result, with a `ccr_retrieve` handle. A very large result (about 24,000 characters or more by default) is shortened from the start.
- **On later turns.** A long result from an earlier turn (4,000 characters or more by default) is replaced by a one-line stub naming the tool, the original size, and a `ccr_retrieve` handle.

The agent fetches the full text back with a handle when it needs it. A list of actions or endpoints that the agent asked for is never shortened. The thresholds are in [Settings → Chat](/guide#settings-chat).

A very long message you send, such as a pasted document, is read whole on its own turn. From the next turn on, the agent sees its start and its end, with a `ccr_retrieve` handle it can fetch the rest with. Chat and the conversation page still show the message whole.

## Per-message usage

Every assistant message carries a small **tok/s** badge: how fast the model wrote its final answer. A badge ending in **avg** shows the reply's average speed instead (see **Average speed** below), which is usually lower, so compare it only with other **avg** badges. Hover it for **This reply**, with how long the reply took beside it. Under that come the model that answered, and a line with how many model calls it made and, on a turn the Auto router sent, `Chosen by Auto · <class>`, marked `(failover)` when the fallback answered. The rest of the card is in groups:

- **Tokens**: **Read** is the tokens the model read, with **Reused from earlier** for the part the provider had kept from before, which usually costs less. A reply that uses tools calls the model more than once, and each call rereads the conversation, so **Read** adds up every call. Then **Wrote**, and **Thinking** when the model thought first.
- **Memory**: **After this reply** is what the next reply starts from. The context meter shows this for the latest reply.
- **Speed**, or **Speed and cost** when the model has pricing: **Writing speed** is tokens per second from the final call's first thought or word to its end. When the final call has no timing, or was too short to time, the card shows **Average speed** instead: everything the reply wrote over its whole time, the wait for the first word included. **Cost** shows what the reply cost.

Last, under **Reported by** and the provider's name, come numbers a provider returns that the common OpenAI usage schema has no field for. So they differ by provider rather than being a fixed list. Hovering a row shows the provider's own field name for it.

The most useful today come from OpenRouter. It reports what your call cost *it* upstream, alongside what it charged you:

| Row | Meaning |
|-------------------------------------------|-----------------------------------------------------------------------------------------------------|
| Upstream inference cost | What the underlying provider charged OpenRouter for the call. Compare against **Cost** to see the routing margin. |
| Upstream inference prompt cost | The input half of that upstream charge. |
| Upstream inference completions cost | The output half. |
| Audio / image / video tokens | Per-modality token breakdown, for multimodal turns. |

Ollama reports nothing beyond the standard schema over its OpenAI-compatible endpoint, so the section is absent there by default. Turn on **useNativeApi** for an Ollama provider in [Settings → LLM Providers](/settings), and its chat requests use the daemon's native API instead. That adds the daemon's own timings, each added up over every model call of the reply:

| Row | Meaning |
|-------------------------------------------|-----------------------------------------------------------------------------------------------------|
| Model time | How long the daemon worked on the calls, from receiving each request to its last token. |
| Loading the model | Time spent loading the model into memory. A large value means the model had been unloaded since the previous turn (see **keepAlive**). |
| Reading the prompt | Time spent reading the prompt. |
| Writing the reply | Time spent writing. **Wrote** divided by this is the daemon's own tokens per second. |

A local daemon reports all four. Ollama Cloud reports **Model time** only, since the other three are timings on the machine running the model, which a hosted service does not expose. The same four appear as `llm_*_duration` histograms on the Chat Performance dashboard.

Metrics are summed across every round of a turn. So a turn that made several tool calls shows the total rather than the last round.

## Exporting a conversation

The composer has an **Export as Markdown** button. It downloads the text of your messages and the agent's replies as a markdown file you can share or archive. Tool calls, reasoning, and older messages the page has not loaded are left out. To include those messages, click **Load earlier messages** first.

## Running subagents

Every subagent run the conversation spawns into its own child conversation gets a row in a list that hangs from the chat header. Inline runs write into this conversation itself, so they get no row, though the list's **N subagents · N running** header counts them. A row appears as soon as its run is spawned and stays after the run ends. The list shows about four rows before it scrolls. Click its header to collapse or reopen it.

Each row shows the run's label (or the subagent's name when the run has no label), its status, and a time: how long a running run has been going, or how long ago a finished one ended. **Running** shows a spinner and **Completed** a plain word. Only **Failed**, **Killed**, and **Timed out** get a colored pill, whose tooltip gives the reason. The status updates in place when the run ends. A background run posts no announce card in the transcript; its outcome is here instead. A run the agent ended its turn to wait for with `subagent_yield` still leaves its announce card.

Click a row to expand it and read that run's transcript in place, read-only. A failed, killed, or timed-out run shows its reason above the transcript. While the run is still going, new messages appear as the subagent writes them. Collapse the row and expand it again, and the transcript you had loaded shows straight away, then catches up with anything written since. If a transcript fails to load, **Retry** in the panel fetches it again. **Open full transcript** at the bottom of the panel opens the child conversation as a full page.

The list holds a conversation's newest 100 runs. **View all →** in its header opens the full list on the [Subagents](/subagents) page, filtered to that conversation.

## Coding runs

When the agent hands work to an [external coding harness](/guide#subagents-acp-harness), a **Coding run** panel docks above the composer. It shows the run's log as the harness works: the folder, each tool call with the file it touched, and the harness's replies. **Kill** stops the run. The panel shows the final status when the run ends, with the reason if the run did not complete.

Only the conversation that started the run shows the panel. A coding run that a [task](/guide#tasks) started has no conversation, so no chat shows it. See [Watching a coding run](/guide#subagents-coding-run-log) for what each line means, and for the other places the log opens.

## The checklist

When the agent works through a task in steps, it can keep a checklist with its `checklist` tool. While a step is still open, the checklist is the first section of the **Activity** panel on the right of the chat, titled **Checklist**. Its header counts the steps done, for example **1 of 3 done**. Done steps are crossed out. While the agent works, the step in progress has a spinner and reads as what the agent is doing, for example "Fixing the parser". The list updates while the agent works.

Click the section's header to fold it; the chat remembers this for every conversation. Folded, the header still names the step in progress, and a green dot appears after the count when a step changes while you are not looking. When the list is too long for the panel, its done steps fold into one row, for example **12 done**, so the step in progress stays in view. Click that row to show them.

When the agent starts a checklist and the window has room beside the conversation, the Activity panel opens by itself. It does not open by itself on a narrow window, beside an outline that took the room first, or after you closed it. Then the Activity button at the top right of the chat shows the progress instead, for example **3 of 7**. Click it to open the panel.

The agent does not always tick off its last step before it replies. If the reply ends with a step still open, the spinner stops and the step shows its plain name, for example "Fix the parser". Folded, the section then shows only the count. The agent ticks the step off the next time it updates the checklist.

When every step is done, the header reads **All 7 done** and a last line says **Completed** with the time. The section stays until it has been in view for 10 seconds, and longer while your pointer or keyboard focus is in it. Then it goes away.

The agent keeps seeing its checklist after older turns are summarized or drop out of its context, on every channel, not only in the web chat. A checklist goes away once every step is done and you have seen it, after `/reset`, or once you send more than three messages without the agent updating it.

## Subagent transcripts are read-only

If you arrive at a conversation that was created by a subagent run (for example, via **Open full transcript** in an expanded subagent row, the "View full →" link on an announce card, or by clicking a row on the [Subagents](/subagents) page), the composer is disabled with the note **Subagent transcripts are read-only**. You can read the transcript but not extend it. While the subagent is still working, the full page shows that it is working and adds its messages as it writes them. A run on an [external coding harness](/guide#subagents-acp-harness) is different: the full page shows its messages as of when you opened it. To follow one live, expand its row in the conversation that spawned it. **← Back to conversation** in the banner returns you to the conversation that spawned it.

## Where to go next

You have the base loop. The next layers are about who answers and where the conversation happens:

- [Agents](/guide#agents): create and configure the agents that show up in the Agent dropdown.
- [Conversations & Channels](/guide#conversations-and-channels): manage prior threads and connect Slack / Telegram / WhatsApp.
- [Subagents](/guide#subagents): fan out child agents from inside a conversation.
- [Skills, Tools & MCP Servers](/guide#skills-tools-mcp): extend what your agents can do.