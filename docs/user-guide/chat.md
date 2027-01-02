# Chat

[Chat](/chat) is where you talk to your agents. You pick an agent, send a message, and watch it think, use tools and reply.

## Send a message {#sending-a-message}

1. Pick an agent in the **Agent:** list at the top. With only one agent, its name shows instead.
2. Type in the message box.
3. Press <kbd>Enter</kbd> to send. <kbd>Shift</kbd>+<kbd>Enter</kbd> starts a new line.

The reply appears as the agent writes it. You can close the tab or open another conversation, and the reply keeps running. Open the conversation again to see it.

To start over, click **New conversation**, the pencil icon below the message box. The old conversation stays saved on the [Conversations](/conversations) page.

Type `/` to see the built-in commands. See [Slash Commands](/guide#slash-commands).

### Send a message again {#send-again}

Press <kbd>↑</kbd> in an empty message box to bring back the last message you sent in this conversation. Press it again for the one before. <kbd>↓</kbd> goes the other way, and ends with what you had typed.

If the box already holds text, <kbd>↑</kbd> moves the cursor first. From the start of the text, it brings back your messages.

To search your messages, type `/history` and a space. See [Find an earlier message with /history](/guide#slash-commands-history).

### When a notice shows above the chat {#notices}

| Notice | What it means | What to do |
|---|---|---|
| **Needs values** | A skill needs a key or setting that has no value. The agent cannot use the skill. | Press **Open Secrets panel** and add the value. |
| **No tools** | The model cannot call tools, so the agent's tools and skills do not work in this conversation. | Pick another model. |

## Send a message while the agent works {#queue}

You can keep typing while a reply runs. Your message waits in line and runs when the reply ends. The **Queue**, in the **Activity** panel on the right, shows every waiting message.

| Button | What it does |
|---|---|
| **Run now** | Stops the current reply and runs this message next. |
| **Pause** | Holds the message until you press **Resume**. The others go on. |
| **Steer** | Hands the message to the running reply. **Redirect** changes what the agent is doing. **Ask** gets an answer, and then the agent carries on. |
| **Cancel** | Removes the message. The current reply goes on. |

Drag a message by its handle to change the order. **Pause all** and **Clear all** act on every waiting message.

Turn on **Always interrupt** to make each new message stop the reply and run at once. It applies to this conversation only.

Up to 20 messages can wait. After that, Chat keeps your message in the box and says **Not queued: 20 messages are waiting**. Waiting messages survive a restart.

### When you cannot steer a message {#steer-limits}

**Steer** does not work for a message with files, or when the reply did not start from you, such as a task result. Point at the button to see the reason. If the agent finishes before your message can join, the message runs on its own later.

## Stop a reply {#stop}

Click **Stop generating**, the red square. The text you already see stays, and the agent can read it later. The next waiting message then runs. To drop the waiting messages, type `/queue clear`.

If the agent had just started waiting for a subagent, Stop ends that subagent as well.

The message you stopped moves to **Interrupted** in the Queue. **Queue again** sends it once more, and **Dismiss** removes it. The list keeps the last 20 in each conversation.

## Reply to, edit, retry or delete a message {#message-actions}

Point at a message to see its buttons. Edit, regenerate and delete are off while a reply runs.

| Button | What it does |
|---|---|
| **Copy to clipboard** | Copies the text. |
| **Reply** | Quotes the message above your next one, so the agent knows what you mean. |
| **Edit & resubmit** | Puts your words back in the message box. Sending them adds a new message. The old one stays. |
| **Read aloud** | Speaks a reply, with the voice you chose in [Speech](/guide#settings-media). |
| **Regenerate response** | Sends the message behind a reply again. |
| **Delete message** | Deletes that one message at once, without asking. |

:::gotcha Regenerate deletes what follows
**Regenerate response** deletes your message, the reply, and everything after them. Then it sends your words and files again. On an older reply, you lose the rest of the conversation.
:::

## Attachments {#attachments}

Click the paperclip, or drop or paste files into the message box. A message takes up to 5 files. An image can be up to 20 MB, and any other file up to 100 MB. You can change these limits under **Uploads** in [Settings](/settings).

| File | What the agent gets |
|---|---|
| **Image** | The picture, if the model has vision. Otherwise a text description, if you set up **Image Captioning**. |
| **Document** | The file's name and place. The agent opens it with a tool. With **OCR** set up, it can read scanned PDFs too. |
| **Voice note** | The audio, if the model takes audio. Otherwise a transcript. Record one with the microphone button. |
| **Video** | The clip, if the model takes video. Otherwise a summary, sample pictures or captions. |

You set up captions, OCR, transcripts and video in [Audio, Image and Video settings](/guide#settings-media).

The **Vision**, **Audio** and **Video** labels below the message box show what the model takes directly. A grayed-out label means that you switched that input off for the agent. Change it on the [Agents](/agents) page.

If an agent says it cannot open a document, check two things. Its file tools may be off, or its model cannot call tools.

## Model and thinking for one conversation {#model-and-thinking}

The model list at the top and the **Think** button below the message box change this conversation only. The agent keeps its own defaults, which you set on the [Agents](/agents) page.

- A change applies from your next message.
- Click **Think** to turn thinking on or off. Point at it to pick a level. The button shows only when the model can think.
- To go back to the defaults, type `/model reset` and `/think reset`.
- A model tagged **no tools** cannot use the agent's tools or skills.

**Auto (best value)** picks a model for each message. It appears once the [Model Router](/guide#settings-agents-model-router) has a model for its Chat class. A line under each reply names the model it chose. **failover** there means the first choice failed. **budget** means it chose a lighter model to save subscription credit.

## Voice mode

Click the wave button below the message box to talk with the agent. Speak, then pause, and the agent answers aloud. Start talking again to interrupt it.

A model that takes audio hears you directly. Otherwise a transcription model on your machine turns your speech into text.

If you see **A question waits in the chat**, close voice mode to answer it.

:::note Stop works differently here
In a voice conversation, the stop button in Chat also drops the waiting messages. It then says so, for example **Stop and drop 2 queued**.
:::

## When a conversation gets long {#long-conversations}

The agent rereads the conversation each time it answers, so a long one costs more. The meter at the top right shows how full it is.

When it is full, JClaw summarizes the oldest messages. A dashed line, such as **Summary 2 · 24 earlier messages summarized**, marks the place. The agent then reads the summary instead of those messages. You can still read them all.

- **Amber** means 80% full.
- **Red** means close to the model's own limit. The agent then does not see the oldest messages.

To make room yourself, type `/compact`. You set the limit in [Chat settings](/guide#settings-agents-chat).

### Find your way with the outline {#outline}

A long conversation gets an **Outline** on the left. It groups your messages into topics. Click a line to go to that message. **Hide outline** closes it. The agent's **Compaction model** writes the topic headings, which uses some tokens.

## Tool calls and reasoning

A reply shows each tool the agent called. Click it to see the call and its result. A model that thinks first shows its reasoning above the reply. Click it to open it.

The line under a running reply can say that the agent waits for you:

| Line | What to do |
|---|---|
| **Waiting for your approval…** | Approve or decline the [coding run that edits JClaw](/guide#coding-runs-edit-jclaw). |
| **Waiting for your answer…** | Answer the question from the [MCP server](/guide#mcp-servers). |

Replies can also hold charts, diagrams, formulas, 3D molecules and YouTube players. To turn charts and diagrams off, clear **Draw visuals in chat** in [Chat settings](/guide#settings-agents-chat).

## When a reply fails or stops short {#errors}

A failed reply says **What broke**, **What to check** and **How to retry**. The full error is in [Logs](/logs).

**Reply was truncated by the model** means that the model reached its output limit. The answer is not complete.

## Usage and cost {#usage-and-cost}

Point at a reply, then at its **tok/s** label. The card shows the tokens read and written, the speed and the cost.

- **Cost** is what the provider billed. If it sent no bill, JClaw uses the list price.
- **▲ 18%** next to the cost means that the bill was 18% above the list price. **▼** means below.
- **Fallback** lists what the agent's second model answered, when the first one failed.
- A model with a price of 0, such as one you host, shows no cost.

For the whole conversation, point at the meter at the top right.

## Running work {#running-work}

Subagents, coding runs, page scrapes and tasks that belong to the conversation show under **Running work** in the **Activity** panel. **Stop** ends one of them and nothing else. Stopping a coding run asks first.

**Chat is waiting** means that the reply cannot go on until that subagent or coding run ends. Stopping the reply, or using **Run now** on another message, can stop that run too. Work without this line goes on by itself.

A coding run says **Thinking** while the coding agent reasons, which can take several minutes. **No update for** and a time means that JClaw has heard nothing from it for that long.

Click the arrow on a subagent or coding run to see its latest steps. **Open full run** opens its own conversation. You can read that conversation but not write in it.

Finished work stays in the list for a short time. Its result stays in the conversation.

## The checklist

For a job with several steps, the agent can keep a **Checklist** in the **Activity** panel. It shows the steps done and the step in progress. It goes away when all steps are done, after `/reset`, or after more than three messages with no update.

## Telegram, Slack and WhatsApp conversations {#channel-conversations}

To write in a conversation from a channel, find it in [Conversations](/conversations) and press **Open in Chat** on its details page. Your message runs on its own, after the messages that wait ahead of it. The Queue only lists other people's messages. You cannot pause, steer or cancel them one by one, but `/queue clear` drops them all, and nobody is told.

When 20 messages wait there, a new one drops the oldest.

If you stop a reply there, the person sees "This reply was stopped." JClaw does not keep the text of that reply.

## Export a conversation {#export}

Click **Export as Markdown** below the message box. The file holds your messages and the replies, without tool calls or reasoning. In a long conversation, click **Load earlier messages** first, or the older ones are left out.

## Where to go next

- [Slash Commands](/guide#slash-commands): every command you can type.
- [Agents](/guide#agents): create and set up agents.
- [Conversations](/guide#conversations): find and manage old conversations.
- [Prompts](/guide#prompts): save messages that you send often.
