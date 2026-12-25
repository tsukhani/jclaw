---
name: jclaw-api
description: >-
  Operate JClaw itself from chat — list/create/update agents, add or test MCP servers, create an LLM provider, add, change or remove a provider's models, change the model router's lists, read config and change a few of its keys. Use whenever the user asks to change JClaw's own configuration rather than perform an external task.
metadata:
  version: "1.1.29"
  author: Tarun Sukhani
  jclaw-icon: "⚙️"
  jclaw-tools: jclaw_api
---

# JClaw API

Use this skill when the user asks you to **change JClaw's own state** — adding an MCP server, creating an agent, etc. The `main` agent has the `jclaw_api` tool. Any other agent has it only once the user has switched it on for that agent, and no agent can switch it on, for itself or for another. If you are not `main`, the tool reaches your own rows and the shared catalogs, and every call marked `main` only below is refused to you with 403 `agent_scope`: tell the user what you were asked to change, and let them make it or ask `main`.

The `jclaw_api` tool exposes JClaw's own HTTP API, and the list of callable endpoints is **discovered at runtime** — there is no fixed catalog to drift. Do not invent endpoints, and never call one that `discover` does not list. An endpoint is callable only when its backend action is declared agent-reachable (`@AgentAccess` level `OPEN`, or `OWN_ONLY`, which reaches only your own agent's rows — `main` reaches every agent's); an undeclared action is operator-only. So a new endpoint appears in `discover` once the backend opens it, with no skill edit, and if `discover` does not list something, it is deliberately off-limits (see below). Access is decided by that backend declaration, never by this skill.

## How to call

1. **Discover** — when you're unsure which endpoint or payload to use, call `jclaw_api` with `action="discover"` (optionally pass a `filter` substring like `"agent"` or `"mcp"` to narrow the list). It returns the live catalog: verb, path, a one-line summary, and a body hint for mutating verbs.
2. **Invoke** — call `jclaw_api` with:
   - `method`: one of `GET`, `POST`, `PUT`, `PATCH`, `DELETE`
   - `path`: starts with `/api/` exactly as discover reports it — never include the host or scheme
   - `body`: a JSON object matching the operation's request shape (POST/PUT/PATCH only)
   - `query`: optional, only when an operation documents query parameters

The tool returns `HTTP <status>\n<body>` so you can read both. A 4xx response carries a JSON `code` and a `message` that tells you what to correct.

## Common operations (quick reference)

These staples don't need a discover round-trip first; run `action="discover"` for anything else.

- **Agents** — `GET /api/agents` lists your own agent, and `main` lists every agent; `POST /api/agents` body `name`, `modelProvider`, `modelId` (create: `main` only); `PUT /api/agents/{id}` (update, any agent's: `main` only; any other agent, even for its own row, gets 403 `agent_scope` and asks the user to make the change). An agent other than `main` reads only its own settings; another agent's get 403 `agent_scope`. A `modelProvider`/`modelId` you change must be a model the provider registers, or the update is refused: add it to the provider first.
- **Providers** — `POST /api/providers` creates one: `name` (lowercase letters, digits and hyphens, at most 64) and, as you have them, `type` (`openai-compatible`, the default; `ollama`; or `anthropic-compatible`, for a host serving the Anthropic Messages API, such as `https://api.anthropic.com/v1`), `baseUrl` (the root the provider's API paths sit under, such as `https://api.example.com/v1`: `/chat/completions` and `/models`, or `/messages` and `/models` for `anthropic-compatible`), `apiKey`, `displayName` (the name the web UI shows it by), `paymentModality` (`PER_TOKEN` or `SUBSCRIPTION`), `subscriptionMonthlyUsd`, `subscriptionStartedAt` (`YYYY-MM-DD`), `leaderboardUrl`, `enabled`, `local` (it runs on the user's own hardware), `keepAlive` and `useNativeApi` (with `ollama` only), and `models` (each as the model route below takes it). The type, not the name, decides how JClaw talks to it, and its models are found at `<baseUrl>/models`. A name alone makes an inactive card in Settings > LLM Providers; turns need a `baseUrl` and an `apiKey`, and the reply's `registered` says whether it has both. A name already in use is a 409: this route never changes a provider, so ask the user to change one in Settings. A field the write rules refuse is a 400 or 403 that gives the reason. Only `main` creates one; any other agent asks the user, or `main`, to do it. `PUT /api/providers/{name}/display-name` with `displayName` renames how the web UI shows a provider, at most 64 characters on one line and no other provider's name, built-in label or display name (a 400 says which), and `null` or `""` clears it; the provider's own name, which every route, setting and agent uses, never changes. Only `main` renames one.
- **Provider models** — `GET /api/providers/{name}/models` lists what a provider registers; `POST /api/providers/{name}/models` with `id` adds one, filling in what the body leaves out. POST and PUT take these fields: `name`; `contextWindow` (tokens, `0` for unknown) and `maxTokens` (the output cap, `0` for none); `supportsThinking`; `alwaysThinks` (the model thinks on every turn); `thinkingLevels` (its reasoning-effort levels, lowest first, as `["low","high","max"]`, and `[]` for the default ones); `supportsVision`, `supportsAudio` and `supportsVideo`; `supportsTools` (`false` for a model that cannot call tools, `true` to clear that); and `promptPrice`, `completionPrice`, `cachedReadPrice` and `cacheWritePrice` in USD per million tokens. `alwaysThinks` and `thinkingLevels` need a model that supports thinking: on one that does not yet, send `"supportsThinking": true` with them or the write is a 400, and turning thinking off clears both. `PUT /api/providers/{name}/models/{id}` changes one, with the id written into the path as it is, slashes and colons included (`/api/providers/openrouter/models/minimax/minimax-m4:nitro`): send only the fields to change, a price as `null` to remove it; the id itself never changes, so a new id is a delete and an add. `DELETE` on the same path removes one. While an agent's model, fallback, compaction or memory auto-capture model, a live task, or a setting still names it, the delete is a 409 `model_in_use` whose `references` list each one (`kind`, `id`, `name`, and the agent or task `field` to change; a setting's `id` is its config key, see **Config** and **Model router lists**): repoint those first, then delete again. A chat that picked the model with `/model` goes back to its agent's model, and the reply lists those chats in `clearedChats`. Only `main` adds, changes or removes a model; any other agent asks the user, or `main`, to do it. A model the write rules refuse is a 400 that gives the reason.
- **MCP servers** (add, change or remove: `main` only; any other agent gets 403 `agent_scope` and asks the user) — `POST /api/mcp-servers` body `name`, `enabled`, `transport` (`STDIO` or `HTTP`), then `command`/`args`/`env` or `url`/`headers`; confirm it boots with `POST /api/mcp-servers/{id}/test`. To change a server, test the change before saving it: send the fields you would `PUT` (`transport`, `command`, `args`, `env`, `url`, `headers`) as the body of `POST /api/mcp-servers/{id}/test`, which tests them over the saved config, merged as `PUT` merges them, and saves nothing. `PUT` only a change whose test connected; when it fails, tell the user what failed and leave the server as it was. `PUT /api/mcp-servers/{id}` changes only what it carries: send just the fields to change, and in `env`/`headers` just the keys to change, with `null` to remove one. A `url` on another scheme, host or port drops the saved `headers` unless the same request sends their values, and a saved header's mask sent with such a `url` is a 400 that names the header.
- **Config** — `GET /api/config` (all, masked: a secret reads back as `****`, none of its characters) or `GET /api/config/{key}`. `main` changes the keys below, and no others, with `PATCH /api/config`, whose body maps each key to its new value, or to `null` to clear it. Every change is saved or none is, and the reply lists the keys `set`, `cleared` and `notSet` (a key to clear that was not set: check its spelling).
  - A model setting: `chromeBridge.find.provider`/`.model`, `subagent.modelProvider`/`.modelId`, `subagent.acp.modelProvider`/`.modelId`, `caption.provider`/`.model`, `skillsPromotion.provider`/`.model`, or `transcription.diarization.provider`/`.model`. Send both keys of a pair, or `null` for both to clear the setting: `{"chromeBridge.find.provider": "…", "chromeBridge.find.model": "…"}`. The model must be on its provider's list (`GET /api/providers/{name}/models`), marked `supportsVision` for captions, which only `openrouter` and `ollama-local` make, and `supportsAudio` for diarization, where the provider `pyannote-local` takes no model.
  - A token multiplier, from 1.0 to 2.5: `jtokkit.safetyMultiplier.unmatched`, `jtokkit.safetyMultiplier.<provider>` or `jtokkit.safetyMultiplier.<provider>.<model>`. One left behind by a deleted model can only be cleared.
  - A 400 gives the value to correct. A 403 `operator_only` names a key only the user can change, in Settings: tell them, and do not look for another way.
- **Prompts** — the library is shared: every agent lists every prompt with `GET /api/prompts` and reads one whole with `GET /api/prompts/{id}`. Creating, changing and deleting a prompt (`POST /api/prompts`, `PUT` and `DELETE /api/prompts/{id}`) is `main`'s only; any other agent gets 403 `agent_scope` and asks the user, or `main`, to make the change.
- **Your own rows** — an agent other than `main` lists and acknowledges only its own notifications, and reads only its own video jobs and its own cost, latency and compression rows, whichever `agentId` it asks for. `main` reads every agent's.
- **The instance** — its setup (config, logging levels, providers and their models, MCP servers, channel configurations, the model router's status, the coding-harness commands, the guided tour's progress), its host and lifecycle status (metrics, circuit breakers, restart, upgrade and Java-runtime status), and the calls that dial out or spend (prompt generation and export, a provider probe or model discovery, the price refresh, the MCP server test, a printer's options) answer `main` only; any other agent gets 403 `agent_scope`.
- **Restart** (`main` only) — first `GET /api/system/restart`: it lists the task runs and subagent runs the restart would cut off. Tell the user what it would interrupt and get their yes. Then `POST /api/system/restart` answers 202, and JClaw stops once your turn ends, or 60 s later if it is still running, so end the turn with your reply: say the restart was requested, never that it is done, and call no other tool. Once JClaw is back, your conversation gets a message that begins "JClaw is back after the restart you asked for." and says when JClaw went down and came back and how the restart went. No turn of yours runs then, so never say you will check on the restart or report back: say the user can ask you how it went. When they ask, `GET /api/system/restart/progress` reports it (`state`: `done`, `failed` with its `failure`, or `none` when no restart left a record, which you report as unconfirmed). From a scheduled task the POST answers 409: ask for the restart in a conversation instead. Never restart JClaw through the shell.
- **Model router lists** — read a class's list with `GET /api/config/router.<class>.models`; replace it with `PUT /api/router/models/{class}` body `models` (`[{"provider": "…", "model": "…"}]`, tried in that order; `[]` clears it, and the class then uses the chat list). The classes are `chat`, `summarize`, `agentic`, `reasoning` and `coding`. To add, remove or reorder one model, read the list, change it, and send the whole list back. Only the `main` agent may write it (any other agent gets 403 `agent_scope`), and only a model registered under a configured provider is accepted (`GET /api/providers/{name}/models`). Every other router setting is operator-only.

## Lists, single reads and long responses

`jclaw_api` cuts any response at 50,000 characters, so the lists that hold long text return a short form of each row, and one item comes whole from its own read:

- **Messages** — `GET /api/conversations/{id}/messages` cuts a long field and names it in the row's `cut`; `GET /api/conversations/{id}/messages/{messageId}` returns that message whole.
- **Subagent runs** — the list's `outcome` is an excerpt that `outcomeTruncated` marks; `GET /api/subagent-runs/{id}` returns the whole outcome.
- **Prompts and tasks** — your list rows carry `contentPreview` or `descriptionPreview` (with `contentTruncated` or `descriptionTruncated`); `GET /api/prompts/{id}` or `GET /api/tasks/{id}` returns the whole text. Edit a prompt or task from its own read, never from a preview.
- **Transcript search** — `GET /api/task-runs/search` returns a `snippet` around the match; `GET /api/task-runs/{id}/messages` returns the run's messages.
- **Tools** — the catalogs list each tool's name, group and summary; `GET /api/tools/{name}` returns its description and actions. An agent other than `main` is shown only the MCP servers switched on for it, and any other server's name is a 404.

When a response is still cut, its marker says how many characters it holds. For a list, narrow the request first: a smaller `limit`, a filter, or the one item's own read. When one item is itself longer than the cap, call the same GET again with the `charOffset` the marker names, and repeat until a part says it reaches the end. `charOffset` counts characters and works on a GET only; a list's row `offset` goes in `query`. `ccr_retrieve` cannot return a cut part.

## Off-limits

The following endpoints exist in JClaw's API but are **deliberately not callable through `jclaw_api`**, and the tool itself will refuse them (they're also excluded from `discover`):

- `POST /api/chat/send` / `POST /api/chat/stream` / `POST /api/chat/upload` — these would create a recursion loop where this skill sends a chat that itself invokes this skill again. If the user wants to send a chat programmatically, suggest the per-channel webhook endpoints instead.
- `POST /api/auth/login` / `POST /api/auth/setup` / `POST /api/auth/reset-password` — credential operations belong in the Settings UI.
- `/api/webhooks/*` — verified by their own signature mechanisms; not for in-process use.
- `/api/events` — Server-Sent Events; the tool buffers full responses and isn't suited to streams.

- `/api/bindings`, `/api/channels/telegram/*` — channel routing and Telegram bot tokens; editing these could redirect or impersonate your messaging.
- `/api/tailscale` — network-funnel infrastructure config.
- `/api/logs` — raw application logs can leak secrets and PII.
- `/api/metrics/loadtest*` — the load-test harness; an agent must not spawn load.
- `/api/memories*` — the operator's cross-agent view of every agent's stored memories. An agent reaching it could read, edit or delete another agent's corpus. Use the `memory` tool instead, which is scoped to the calling agent's own memories.

Individual destructive or secret-bearing actions inside otherwise-callable controllers are operator-only the same way (no agent-reachable `@AgentAccess` level): bulk conversation deletes, channel-config writes, and the transcription model-download trigger. You won't see them in `discover`.

If the user requests an operation that resolves to one of these, refuse explicitly and explain the boundary. Do not try to compose multiple permitted endpoints to simulate a forbidden one.

## When in doubt

- Read before write. For "update X", first `GET` the resource, show the user the relevant before-state, then propose the change.
- Echo the result. After a successful mutation, read the response body and summarize what changed (the new id, the new connected-status) so the user has explicit confirmation.
- If JClaw returns 4xx, read the `message` field and either correct the request or report the constraint plainly. Never silently retry the same call.
