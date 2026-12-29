# Memories

Your agents remember facts from your chats and use them later. The [Memories](/memories) page shows what they remember. Go there to correct or delete it.

## How agents save memories

After a reply, JClaw looks for facts worth keeping, such as your preferences, decisions and lessons. This happens in the background, so you do not wait. One reply adds at most 5 memories.

Each agent has its own memories. A subagent saves none. The agent that started it saves what matters.

JClaw does not save:

- a greeting or a short "thanks"
- a message that is one of your saved [prompts](/guide#prompts)
- a voice mode chat, unless you ask the agent to remember something
- a fact that the agent already has

A newer fact replaces an older one. "Lives in Porto" replaces "lives in Berlin". The older one stays on the page, marked **superseded**, and agents do not use it.

### Ask an agent to remember or forget {#remember-or-forget}

Say "remember that…" or "forget what I told you about…". The agent tells you what it saved or deleted. **Forget** deletes every memory of that fact, and you cannot undo it.

A fact you ask an agent to remember becomes a **core** memory, which loads on every turn. So does a fact about who you are, such as your name or where you live. An agent can hold 20 of these. When they are full, the agent asks you what to do.

Any agent but the Main Agent needs the `memory` tool for this. Turn it on on the agent's [page](/agents).

### Turn saving off, or make it cheaper {#autocapture}

Saving costs one or two model calls for a reply. On the agent's page, under **Memory Autocapture**, you can:

- pick a cheaper **Extractor model**, which finds the facts
- switch saving off

With saving off, the agent still uses its memories. It can still remember a fact when you ask.

## What is never saved {#what-never-gets-stored}

JClaw refuses a memory that contains one of these:

- **A secret:** an API key, a token, a private key, a valid card number, or text such as `password=…`.
- **An order to the agent**, such as "ignore all previous instructions". The agent would read it again in every later chat.

:::gotcha A password in a sentence can get through
JClaw knows a secret by its form. A plain sentence such as "my password is…" does not have that form. Do not give passwords to an agent in a chat.
:::

## Memories from other people's messages {#memories-from-guests}

Other people may message your agent on a [channel](/guide#channels). The agent remembers what they say for that chat only:

- It uses the memory only with the same person, or in the same group, on the same channel. `/new` does not clear it.
- It never uses the memory in your web chat, in another person's chat, or in a task.
- The memory never becomes **core**, and never changes one of yours.

You see these memories on the Memories page, and you can delete them there.

### What other people can get from your memories {#guests-and-your-memories}

| Agent | What it uses when someone else writes |
|---|---|
| **The Main Agent** | Only the memories of that chat, none of yours. |
| **Any other agent** | Its other memories too, yours included. |

:::gotcha Keep private facts away from shared agents
If other people can message an agent, its answers can contain what you told it. Tell private facts only to the Main Agent, or to an agent that nobody else can message.
:::

A task that someone else set up on the Main Agent uses no memories.

## Categories and importance

Each memory has a category and an importance from 0 to 1. A higher importance brings the memory back more often.

| Category | Starts at | What it is for |
|---|---|---|
| `core` | 0.9 | Facts the agent must always know, such as who you are |
| `preference` | 0.7 | How you like things done |
| `decision` | 0.7 | Choices that are settled |
| `lesson` | 0.6 | What went wrong or right, and why |
| `fact` | 0.5 | Other facts |
| `entity` | 0.5 | People, systems and things |

## How memories come back

- **Core memories** load on every turn. They need an importance of 0.8 or more, and at most 20 load.
- **Other memories** load when they match your message, up to 10 for each message.

An old memory slowly loses its place to newer ones, but JClaw never deletes it for its age. Important memories fade more slowly, and each use makes a memory fresh again.

By default, a memory matches by its words. To match by meaning, turn on [vector memory](/guide#settings-security-memory-embeddings).

### When an agent has too many core memories {#too-many-core}

The agent's page then shows **over the limit** beside **Core memories**. The extra ones do not load on every turn. Press **Migrate excess** to move them to other categories. The agent's own model decides where each one goes, and nothing is deleted.

## The Memories page

Type a filter in the search box. You can combine several.

| Filter | What it shows |
|---|---|
| `q:invoice` | Memories that contain the word |
| `agent:main` | Memories of one agent |
| `category:core` | One category |
| `importance:>0.8` | Memories above an importance |
| `status:superseded` | Replaced memories. `status:all` shows every memory. |

From the list you can:

- **Change the importance:** type a new number in the row. A number near 0 makes the memory come back rarely.
- **Confirm a memory:** press **Confirm**. The row then shows **Human-reviewed**. **Unverified** only means that nobody has checked it.
- **Delete:** select rows and press **Delete**.
- **Export:** download the memories that match your filter, up to 500, as a JSON file.

:::gotcha Delete all covers every agent
**Delete all matching** deletes everything your filter finds, on every page of the list. Without a filter, the button is **Delete all**, and it deletes the active memories of all your agents. You type `delete` to confirm, and you cannot undo it.
:::

If a note says that the search index rebuild failed, searches can miss memories. See [Database](/guide#settings-database).

## Tune memory {#tuning}

| To do this | Change this |
|---|---|
| Use more or fewer memories in each turn | [Limits](/guide#settings-security-memory-limits) |
| Find memories by meaning | [Embeddings](/guide#settings-security-memory-embeddings) |
| Put recalled memories in a better order | [Reranker](/guide#settings-security-memory-reranker) |
| Save more or fewer facts from one reply | `memory.autocapture.maxPerTurn`, 5 by default |
| Stop core memories from loading | `memory.coreload.enabled` to `false` |
| Stop old memories from fading | `memory.decay.enabled` to `false` |

The last three have no control on the page. Set them through the [config API](/guide#settings-security-source-only-controls).
