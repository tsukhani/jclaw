# Conversations

The [Conversations](/conversations) page lists your chats with every agent, from the web chat, voice mode, hosted apps, Telegram, Slack and WhatsApp. Use it to find an old chat, organize your chats, or delete them.

Chats that belong to a subagent are not here. Find them on [Subagents](/subagents).

## Find a conversation {#filtering-and-search}

Type a word in the filter bar and press Enter to search the messages. Put two or more words in quotes, or JClaw searches only for the last one. To narrow the list, type a key, a colon and a value:

| Key | Example | Shows |
|---|---|---|
| `q:` | `q:morning` | Conversations with this word in a message. A word with no key does the same. |
| `name:` | `name:planning` | Names that contain this text |
| `channel:` | `channel:slack` | One of `web`, `voice`, `app`, `telegram`, `slack` or `whatsapp` |
| `agent:` | `agent:research` | One agent's conversations |
| `peer:` | `peer:123456789` | One chat, such as a Telegram user id, a Slack channel id or a phone number |
| `tag:` | `tag:"q3 launch"` | Conversations with this whole tag. Repeat it to ask for several tags at once. |
| `starred:` | `starred:true` | Only starred ones. `starred:false` shows the rest. |
| `side:` | `side:true` | Only side conversations, which you start with `/side` |

You can combine keys. The **×** on a filter removes it. **Save current view...** keeps a set of filters for later, in this browser.

:::note Search results are missing
A note under the filter bar says when JClaw is rebuilding its search index. Until it ends, a search can miss messages. JClaw then runs your search again.
:::

## Read the list {#what-each-row-shows}

| Column | What it shows |
|---|---|
| **Name** | The first message you sent, until you rename it. Tags and status labels show here too. |
| **Channel** | Where the conversation takes place |
| **Agent** | The agent that answers |
| **Peer** | The person, group or channel on the other side |
| **Messages** | All saved messages, tool calls and their results included |
| **Last Activity** | When the conversation last changed |

Press a row to open it in [Chat](/chat). The buttons under **Actions** are **Edit tags**, **Rename**, **Pin to top**, **View details** and **Quick preview**.

## See what is running {#running-conversations}

Busy conversations move to a **Running** section at the top, and go back when the work ends. The page updates by itself. Labels beside the name say what is happening:

| Label | Meaning |
|---|---|
| **Running 1:05** | An agent has been working on a reply for this long. |
| **2 in background** | Two jobs continue after the reply, such as subagents, coding runs, scrapes or tasks. |
| **Waiting for you** | A coding run wants to change JClaw's own files, or an MCP server asks you something. Open the conversation to answer before the time runs out. |

To stop a job, open the conversation and use the [Background](/guide#chat) section in Chat.

## See a conversation's details {#view-details}

**View details** opens a page you can only read. It shows every message, the model behind each reply, the links to other conversations, and the totals for tokens and cost.

A dashed line marks each place where JClaw summarized older messages. Press it to read the summary. **In use** means that the agent reads that summary in place of the older messages. With any other label, it does not.

## Rename, star and pin {#naming-starring-and-pinning}

- **Rename:** press the pencil, type a name of up to 100 characters, and press Enter. Escape cancels.
- **Star:** press the star beside the name. Then find your starred conversations with `starred:true`.
- **Pin:** press the pin to keep a conversation in a **Pinned** section above the list. You can pin 10. To pin another, unpin one first.

## Tag conversations {#tags}

A tag is a short label, such as `invoices`, that groups related conversations.

1. Press the tag button in the row.
2. Type a tag and press Enter. Commas separate several tags. JClaw suggests tags you already use.
3. Press the **×** on a tag to remove it.
4. Press the tag button again to finish.

Press a tag on a row to filter the list by it. JClaw saves tags in lowercase. A tag can have 40 characters, and a conversation can have 20 tags.

An agent with the `conversation_tag` tool can tag its own conversations. It cannot replace the whole list of tags. See [Tools](/guide#tools).

## Link related conversations {#links}

A link joins two conversations that belong together.

1. Press **View details** on one of them.
2. Under **Linked conversations**, type part of the other one's name.
3. Press it in the list that appears.

The **×** beside a link removes it. A **side link** joins a side conversation to the one it started from, and you cannot remove it.

An agent with the `conversation_link` tool can link its own conversations.

### See linked groups {#linked-groups}

The second button beside the page title switches from **List** to **Linked groups**. Each group is a section of its own. If A links to B, and B links to C, all three are in one group.

A filter shows a whole group when one of its conversations matches. **Not linked** holds the rest. This view has no **Running** or **Pinned** section and no **Delete all**.

## Export conversations {#exporting}

| To get | Do this |
|---|---|
| **One conversation as text** | Press **View details**, then **Export conversation as Markdown**. |
| **The list as a table** | Press **Export** in the filter bar. From the list, `conversations.csv` holds the running and pinned conversations and the page on screen. It has one line for each conversation, and no messages. |

## Delete conversations {#deleting}

- **Some of them:** tick the rows and press **Delete**. The button shows how many you ticked.
- **All of them:** press **Delete all**, and type `delete` to confirm. With a filter on, the button says **Delete all matching** and deletes only what the filter shows.

**Delete all** skips pinned and running conversations. To delete one of those, unpin it, or wait until its work ends.

A side conversation stays when you delete the one it started from.

:::gotcha Deleting is permanent
You cannot undo it. JClaw deletes the messages and attached files. It also deletes every subagent run that the conversation started, with its transcript, and stops programs it left running. To keep a transcript, open it from [Subagents](/subagents) and press **Export as Markdown** in Chat first. That file holds only the messages on screen, so press **Load earlier messages** before you export.
:::
