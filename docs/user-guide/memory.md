# Memories

Agents remember. After each conversation turn, JClaw extracts durable, reusable facts in the background. These include preferences you stated, decisions made, and lessons learned. It stores them per agent. Memories flow back into later sessions: the most important load at session start, and the rest are recalled when relevant to what you ask. The [Memories](/memories) page (sidebar → **Admin**) is where you inspect and curate everything your agents have captured.

## How capture works

Capture is automatic. It happens in the background after a turn completes, so it never delays a reply:

1. A cheap **attention gate** skips trivial turns (greetings, bare acknowledgements). So the system does not pay an extraction call for "thanks". A turn whose text is one of your saved prompts is skipped too, because the prompt already keeps its instructions.
2. An **LLM extractor** reads the turn and proposes candidate memories. Each candidate has a category and an importance score. At most 5 are kept per turn.
3. Each candidate is **deduplicated** against the agent's recent memories. A near-duplicate of something already stored is dropped, not appended.
4. A **consolidation judge** runs on the same capture model. It compares each new memory with stored ones on the same subject. When the new one replaces an older memory, the judge marks the older one **superseded**. For example, "lives in Porto" supersedes "lives in Berlin". The newer memory always wins. An older one is kept if the newer text would lose its content. When the new memory instead adds to one already stored, such as a step added to a routine, the judge links it to that memory, and both stay. If the judge fails, the new memories are simply stored alongside the old.

An explicit instruction takes a different route. The agent's `memory` tool (recall, store, forget) answers "remember that…" and "forget what I told you about…" directly. It reports exactly what it touched. Storing something already known is a no-op, not a second row. A `core` memory comes from this tool, or from capture when a fact says who you are: your name, your family, or where you live or work. Any other candidate the extractor labels `core` is stored as `fact`. A guest's memory is never `core` (see [Memories from guests](#memory-memories-from-guests)).

The core cap (`memory.coreload.maxCount`, default `20`) also applies at storing. Once an agent holds that many core memories, the tool refuses a new one, and the agent asks you instead: store it under another category, or name a core memory to forget first.

Capture applies to your operator-facing agents only. [Subagents](/subagents) never capture: their work returns to the parent, which captures what matters. Each agent has its own **Memory Autocapture** toggle and an optional extractor-model override on its [Agents](/agents) edit form. Point the override at a cheap model to keep extraction costs negligible.

### What never gets stored

Two deterministic guards run on every candidate at write time. They are independent of the extractor's judgment:

- **Secrets**: API keys, bearer/JWT tokens, private-key blocks, explicit `password=...` assignments, and valid card numbers are refused. A credential must never reach the long-term store.
- **Prompt injection**: memory text is re-read by the agent in future sessions. So a hostile instruction stored as a "fact" would become persistent. Injection phrasing, exfiltration payloads, and invisible-unicode smuggling are refused wholesale.

A tripped guard drops the whole candidate. Losing one memory is cheaper than persisting a live credential or a hostile directive.

### Memories from guests

A guest is anyone other than you who messages an agent on a channel (see [Who a bot answers](/guide#conversations-and-channels-who-a-bot-answers)). What a guest tells the agent is remembered for that guest's chat only:

- A guest's memory is recalled only in a chat on the same channel with the same person, or in the same group. It is still recalled after `/new`, because the new conversation is with the same person.
- It is never recalled in your web chat, in another guest's chat, or in a scheduled task.
- It is never `core`. When a guest asks the agent to remember something, the tool stores it as `fact` and replies "Remembered [fact]: …". Capture stores a guest's facts about who they are as `fact` too.
- When a guest repeats or contradicts one of your memories, your memory stays as it is.
- On the Main Agent, a guest's turn sees none of your memories, only that chat's guest memories, and no `core` memories are loaded. Your own turns on the Main Agent still see yours, and so do its tasks that fire with `jclaw_api`. A task that fires without it, such as one a guest set up, sees no memories at all (see [Tasks](/guide#tasks-tips-and-gotchas)).

The [Memories](/memories) page still lists every memory, guests' included, so you can review or delete them there.

## Categories and importance

Every memory carries one of six categories and an importance score from 0 to 1:

| Category | Default importance | What it is for |
| --- | --- | --- |
| `core` | 0.9 | Identity-level facts the agent should always know. Auto-loaded every session. |
| `preference` | 0.7 | How you like things done. |
| `decision` | 0.7 | Choices that were settled and should not be re-litigated. |
| `lesson` | 0.6 | Something that went wrong (or right) and why. |
| `fact` | 0.5 | Reference data, recalled when relevant. |
| `entity` | 0.5 | People, systems, and things the agent works with. |

Importance drives everything downstream: recall ranking, and whether a `core` memory qualifies for session auto-load. You can adjust it inline on the Memories page. Raising a memory toward 1.0 makes it surface more. Dropping it toward 0 quietly retires it without deleting.

## How memories come back

Two paths return memories to the agent:

- **Core auto-load**: `core`-category memories at or above the importance threshold (default 0.8) are injected into every session at start. They are capped at 20 entries, a count of whole memories, not a token budget (see [Tuning](#memory-tuning)).
- **Per-turn recall**: each message triggers a relevance search over the agent's memories. A guest's memories are searched only in that guest's chat. The best matches (up to 10) are injected for that turn only. Recalled text is framed to the model as stored reference data, **not** instructions. This is the soft counterpart of the write-time injection guard.

Recall ranking decays with age. A memory's score fades on a 30-day half-life, counted from when it was last changed or last recalled. Importance stretches the half-life (about 84 days at importance 0.9). Decay bottoms out at a quarter of the score and never deletes anything. An old memory still surfaces when nothing fresher competes.

An agent can end up holding more core memories than the cap. The excess is stored but never auto-loaded. Its edit form on the [Agents](/agents) page shows a **Core memories** card with the count against the cap, and a **Migrate excess** button that is enabled once the agent is over the cap. The button asks the agent's own model to refile each memory beyond the cap under the category that fits it best. The ones that fit within the cap stay core, and nothing is deleted. A memory the model cannot classify stays core, so you can run it again.

By default, relevance is keyword-based. Enabling **vector search** adds semantic recall. For example, "what did we decide about invoicing?" finds a memory that never uses the word "invoicing". The two result lists are blended by reciprocal-rank fusion. The backend is picked automatically: `pgvector` on PostgreSQL, or an embedded Lucene HNSW index otherwise. See [Tuning](#memory-tuning) below.

## The Memories page

The [Memories](/memories) page is a cross-agent table. Its columns are: owning agent, memory text, category badge, importance, created date, and provenance. Provenance is a trust badge (**Human-reviewed**, **Machine-confirmed**, or **Unverified**), a **Firm** or **Tentative** graph badge, and how many times the memory has been corroborated (×N). Hover the cell to see who wrote it and the conversation it came from. The filter bar composes free text with per-field predicates, for example:

```
q:invoice category:core importance:>0.8 agent:main status:superseded
```

`status:` picks between **active** (the default, the same set recall sees), **superseded**, and **all**. A memory replaced by a newer one is kept, not deleted. It renders dimmed with a **superseded** badge whose tooltip says when it was superseded and by which memory. It is excluded from recall.

From a row you can:

- **Adjust importance** inline (0 to 1, in 0.05 steps). The change takes effect on the next recall.
- **Confirm**: records your review, making the memory **Human-reviewed** and **Firm**. The button is gone once it is.
- **Delete**: select rows with their checkboxes and use **Delete**, or use **Delete all matching** to clear everything the active filters match (behind a typed confirmation). Both are permanent. Delete anything wrong or stale. A bad memory recalled into future sessions is worse than no memory.

The table is paginated at 20 rows per page. Sorting and paging run server-side, so a filter applies to the whole store, not just the visible page. The **Export** action downloads the whole matching set (up to 500 entries) as a JSON snapshot. Narrow the filters if you are near that cap.

If a note under the search box says that the search index rebuild failed, searches and recall can miss memories. **Settings › Database** says what to do.

## Tuning

Day-to-day knobs (the per-agent capture toggle, the extractor model) live on the [Agents](/agents) page. The three memory sections under [Settings](/settings) › Memory cover the rest:

- **Limits**: how many memories reach the prompt. `memory.coreload.maxCount` (default `20`) caps the core-memory block loaded at session start. `memory.recall.limit` (default `10`) caps the memories recalled per turn. These two counts are the only bound on their blocks. Both are counts of whole memories; a value below 1 disables the block. **Linked memories recalled together** (`memory.recall.clusterMax`, default `10`): when a recalled memory is linked to others, such as a routine and the steps added to it later, they come in together, up to this many, on top of the recalled limit. **Consolidation overlap** (`memory.consolidation.shortlist.minContainment`, default `0.3`): a stored memory holding at least this share of a new memory's words is shown to the consolidation judge. Words found in over a tenth of an agent's memories, such as your name, are not counted.
- **Embeddings**: the vector-memory toggle, plus its provider and model. See below.
- **Reranker**: an optional second pass. It re-orders the shortlist recall found, before the shortlist reaches the prompt (`memory.rerank.enabled`, `.provider`, `.model`; off by default).

The remaining knobs have no Settings section. They live in the config store (`POST /api/config`):

| Key | Default | Meaning |
| --- | --- | --- |
| `memory.coreload.enabled` | `true` | Auto-load `core` memories at session start. |
| `memory.coreload.minImportance` | `0.8` | Importance floor for auto-load. |
| `memory.autocapture.maxPerTurn` | `5` | Max memories captured from one turn. |
| `memory.autocapture.maxTokens` | `1024` | Output budget for the extractor call. A reply this cuts off keeps its complete memories, and a warning in the log says so. |
| `memory.autocapture.dedup.threshold` | `0.85` | Similarity above which a candidate is a duplicate. |
| `memory.autocapture.dedup.scanLimit` | `100` | Recent memories compared during dedup. |
| `memory.consolidation.enabled` | `true` | Run the consolidation judge after capture. |
| `memory.consolidation.maxTokens` | `512` | Output budget for the judge call. |
| `memory.consolidation.shortlist.minJaccard` | `0.2` | Word overlap at which a stored memory is shown to the judge. |
| `memory.consolidation.shortlist.maxPerCandidate` | `5` | Stored memories shown to the judge per new memory. |
| `memory.decay.enabled` | `true` | Fade older memories in recall ranking. |
| `memory.decay.halfLifeDays` | `30` | Decay half-life in days, before the importance stretch. |
| `memory.decay.importanceBoost` | `2.0` | Half-life stretch per unit of importance: `halfLife × (1 + boost × importance)`. |
| `memory.decay.floor` | `0.25` | Lowest multiplier decay can reach. |

Vector search is opt-in, from **Settings › Memory › Embeddings**: the Vector memory toggle, then a provider and model. No model is picked for you, and vector search starts only once one is saved. It is not a `conf/application.conf` edit and needs no restart. The keys (`memory.jpa.vector.enabled`, `.provider`, `.model`, `.dimensions`) live in the config store like any other setting.

**The provider must be one you marked local**. The **local** flag sits on a provider's LLM Providers card (`provider.<name>.local`), and it is pre-set for Ollama Local, LM Studio, vLLM, and llama.cpp. The base URL is not consulted. Embedding a memory sends its full text to the provider. Reranking renders the whole candidate shortlist into a prompt. For both reasons, these features are restricted to a provider you mark local, on this machine or another of yours. The picker lists only local providers. The backend rejects a non-local value even if the key is set directly. Models are discovered live from the provider, because embedding models are usually absent from the stored catalog.

Save is gated on a probe (**Check the model before saving**). The probe confirms the model embeds and records its dimension. Changing the model afterwards marks the corpus **needs re-embedding**. The mark comes with a re-embed action that rewrites the existing vectors against the new model.

When the embedding provider is unavailable, recall degrades gracefully to keyword-only. Memory never blocks the agent. The same applies with vector memory off entirely: recall and duplicate detection fall back to keyword matching.