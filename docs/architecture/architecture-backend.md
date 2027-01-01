# Backend Architecture — Play 1.x / Java 25

## Executive summary

The backend is a single Play 1.x Java process serving:
1. A JSON API for the Nuxt SPA (`/api/*`).
2. Webhook endpoints for Slack/Telegram/WhatsApp.
3. A catch-all route that serves the pre-built SPA from `public/spa/`.
4. Background jobs for task scheduling, browser reaping, event-log cleanup, MCP startup, health probes, and graceful shutdown.

The architectural style is **service-oriented with a static-method convention** dictated by Play 1.x — controllers, services, and jobs are static methods on classes (no DI container, no Spring). Cross-cutting concerns (auth, JSON body parsing, transactions) are implemented as small utilities (`AuthCheck @Before`, JSON body reading, `services.Tx`) rather than AOP.

## Technology stack

> The **Version** column lists the stable major line only. Exact pinned versions are the source of truth in `build.gradle.kts` (deps) and `.play-version` (the Play fork) — this table is not maintained per patch bump.

| Category | Choice | Version | Rationale |
|---|---|---|---|
| Framework | Play Framework | 1.13.x (custom fork `tsukhani/play1`, exact patch in `.play-version`) | Established convention in the org; fast hot-reload; no Spring weight. Fork adds JDK 25, Jakarta Persistence, HTTP/2+HTTP/3. |
| Language | Java | 25 (`java.source=25`) | Virtual threads used across task execution and LLM streaming. |
| ORM | JPA via Hibernate | bundled | `play.db.jpa.Model` superclass; `jpa.ddl=update` in both dev and prod; Caffeine L2 + query cache (JCLAW-205). |
| DB (dev) | H2 file | `jdbc:h2:retry:./data/jclaw;MODE=MYSQL;AUTO_SERVER=TRUE;CACHE_SIZE=65536;WRITE_DELAY=0` | Persists across restarts; MySQL mode for fewer surprises when switching to Postgres. |
| DB (prod) | H2 file | the same | PostgreSQL is not supported yet; its template in `application.conf` is commented out. |
| Pool | HikariCP (Play-bundled) | dev 5–20, prod 5–64 | Prod pool raised to 64 (chat streams hold a JPA connection for the SSE wait). |
| Outbound HTTP | **OkHttp 5** | `okhttp-jvm` 5 + `okhttp-sse` | Single outbound stack via `utils.HttpFactories`; virtual-thread dispatcher; pluggable DNS for SSRF. No `java.net.http.HttpClient` in `app/`. |
| LLM | Ollama/OpenRouter/TogetherAI | — | Sealed `LlmProvider` hierarchy; OpenAI-compatible wire format. |
| Full-text search | Apache Lucene | 10 | `services.search.LuceneIndexer` owns per-scope `FSDirectory` under `data/jclaw-lucene/`. |
| Scheduling | db-scheduler | 17.x | Persistent task scheduling (`scheduled_tasks` table) with atomic row-claim, retries, heartbeat recovery. |
| Browser automation | Playwright for Java | pinned in `build.gradle.kts` | Chromium downloaded on first browser use into `PLAYWRIGHT_BROWSERS_PATH=/app/data/pw-browsers` in Docker. |
| Document parsing | Apache Tika | 4 | Tika parsers package with several excludes (lucene, mail) to slim the deploy; Tesseract OCR subprocess. |
| Markdown | flexmark | 0.64.x | Plus extensions: tables, strikethrough, tasklist, autolink, typographic. |
| PDF | Apache PDFBox | 3 | PDF output for exports, laid out by `services.pdf.MarkdownPdf`. |
| Tokenization | JTokkit | 1.x | `llm.TokenUsageEstimator`, Caffeine-memoized prompt measurement. |
| Histograms | HdrHistogram | 2.x | In-memory latency metrics (`/api/metrics/latency`). |
| JSON | Gson | bundled | Single `GsonHolder.GSON` used everywhere for stable serialization. |
| Testing | JUnit 6 (Jupiter 6.x) | bundled by the fork (`framework/lib`) | Play `UnitTest`/`FunctionalTest`; runs headless via `./gradlew test`. |

## Architecture pattern

**Layered request-pipeline** with explicit integration points. The natural flow for a chat request:

```
HTTP request ─► AuthCheck @Before ─► ApiChatController.send|streamChat
                                         │
                                         ▼
                        ConversationService.findOrCreate (Tx)
                                         │
                                         ▼
                               AgentRunner.run(streaming)
                                 │              │
                                 ▼              ▼
                      LlmProvider.chat /      ToolCallLoopRunner
                      chatStream (OkHttp 5,     (per tool call)
                       retry, SSE parse)
                                 │              │
                                 └──────┬───────┘
                                        ▼
                            Tool-loop until stop (bounded)
                                        │
                                        ▼
                        Persist Message rows, return response
```

For channel webhooks, the prelude changes: `WebhookXController.webhook` → verify signature → `AgentRouter.resolve(channelType, peerId)` → `AgentRunner.run` → matching `channels.Channel` adapter for outbound push.

## Key subsystems

### Agent pipeline (`app/agents/`)

- **`AgentRouter`** — 3-tier routing: exact peer match (channel + peer) → channel-wide binding → main-agent fallback.
- **`AgentRunner`** — Prompt assembly + LLM call + tool loop. Config-driven round cap (`chat.maxToolRounds`). Streaming mode surfaces callbacks (`onInit`, `onToken`, `onReasoning`, `onStatus`, `onComplete`, `onError`). Client-disconnect cancellation via `CancellationManager` checked between rounds and inside providers.
- **`SystemPromptAssembler`** — Builds the composite system prompt (agent config + tools + skills + memory + workspace Standing Orders).
- **`ToolCatalog` / `ToolRegistry`** — Discovers `tools.*` implementations + MCP tools and exposes their declarative schema to the LLM; `ParallelToolExecutor` runs independent calls concurrently.
- **`SkillLoader` / `SkillVersionManager`** — File-system skill loading with version bookkeeping.
- **Context management** — `ContextWindowManager`, `CompactionGate`, and `SessionCompactor` keep prompts within the model's window; `CompressionPipeline` compresses oversized tool output.
- **Subagents** — `SubagentSpawnTool`/`SubagentYieldTool` + `SubagentRegistry` spawn child agent runs (recorded as `SubagentRun` rows).

### LLM layer (`app/llm/`)

- `sealed abstract class LlmProvider permits OpenAiProvider, OllamaProvider, OpenRouterProvider, TogetherAiProvider` — shared retry policy (max 3, backoff 1s/2s/4s), OpenAI-compatible JSON, SSE parsing.
- `OkHttpLlmHttpDriver` — the single HTTP driver: single-shot via `Call.execute()`, streaming via `okhttp-sse` `EventSource`. Clients come from `HttpFactories.llmStreamingGuarded()` / `llmSingleShotGuarded()`.
- `ProviderRegistry` — loads provider configs from the `Config` table, caches with a 60s refresh, resolves by name (substring match), excludes image-only providers.
- `LlmTypes` — `ChatMessage`, `ToolDef`, `ChatRequest`/`Response`, reasoning/thinking metadata, `Usage`.
- `TokenUsageEstimator` — JTokkit-backed counting with a Caffeine memo cache (was the #1 CPU hotspot before memoization).

### Tool system (`app/tools/`)

35 built-in tool classes: shell exec, filesystem (Read/Write/List/Delete), web fetch (SSRF-guarded) + web search, Playwright browser, documents (Tika), image/video generation, conversation history/list/send, tasks, subagent spawn/yield, message/reminder dispatch, checklist, datetime, the internal `jclaw_api` tool, plus a load-test sleep tool. Per-agent enablement is controlled by `AgentToolConfig`. `ShellExecTool` consults `AgentSkillAllowedTool` at call time — not the skill's `SKILL.md` file — to prevent allowlist expansion via filesystem-write.

**`ShellExecTool` security posture (JCLAW-146):** the allowlist validates only the first token of the command string; the rest is handed to `/bin/sh -c`, which means shell composition (`;`, `&&`, `||`, `|`, `$(...)`, redirects) is fully available. This is intentional — the agent runs with the same OS privileges as the Play process, so per-token metacharacter-level gating would only move the goalposts while breaking legitimate composition (`cd build && make`, `git log | head`). Sandboxing lives at the `resolveWorkdir` containment check, the env-variable filter and the opt-in `shell.sandbox` OS sandbox (`HarnessSandbox`), not at the shell-syntax layer. Operators who need hard isolation wrap the Play process itself (firejail, Docker).

### MCP client (`app/mcp/`)

`McpClient` is a JSON-RPC state machine (DISCONNECTED → INITIALIZING → READY) over a pluggable `McpTransport` (`McpStdioTransport` for child processes, `McpStreamableHttpTransport` for SSE). Discovered tools are bridged into `agents.ToolRegistry` via `McpToolAdapter`. Servers are configured as `McpServer` rows and reconciled by `McpConnectionManager`. Protocol versions `2025-06-18` and `2026-07-28`, era detected per server.

### Memory (`app/memory/`)

`MemoryStore` interface with a single implementation, `JpaMemoryStore` (the `memory` table) — the former pluggable `Neo4jMemoryStore` was dropped (`MemoryStoreFactory.create()`), so vector similarity uses the store's dialect backend and the graph/ontology is per-agent JSONL under `data/memory-graph/`. Memory rows are agent-scoped. Recall is hybrid — keyword plus vector similarity, blended by reciprocal-rank fusion (`ReciprocalRankFusion`) — and the vector backend is dialect-driven: `pgvector` on Postgres (provisioned by `PgVectorProvisioner`), an embedded Lucene HNSW index on H2. Supporting pieces: `MemoryAutoCapture`, `MemoryReranker`, `MemoryDecay`, `MemoryAttentionGate`, `MemoryCategory`, `MemorySafety`.

**Vector memory is configured through the config store, not `conf/application.conf`.** The keys `memory.jpa.vector.enabled` / `.provider` / `.model` / `.dimensions` are written by `POST /api/config` from Settings › Memory › Embeddings; none of them appears in `application.conf`, and no restart is involved. Saving is gated on an embedding probe that confirms the model embeds and records its dimension, and changing the model, or an embedding that fails, marks the corpus for re-embedding (`/api/memories/reembed`).

**Embedding and rerank providers are restricted to local ones (JCLAW-939)** — embedding sends a memory's full text to the provider, and `MemoryReranker` renders the whole candidate shortlist into its prompt, so both must run on the host for memory text never to leave it. `ConfigService` rejects a non-local value, so the constraint holds even against a direct `POST /api/config`; the Settings picker narrows the choice rather than being what enforces it. Prompt-facing bounds are `memory.coreload.maxCount` and `memory.recall.limit` — the only limits on their blocks since the token budgets were removed in JCLAW-955/979 for dropping verbose memories rather than low-ranked ones.

### Background jobs (`app/jobs/`)

Play `@Every`/`@OnApplicationStart` jobs (task *execution* is owned by db-scheduler, not a custom poller):
- **Scheduling bootstrap** — `DbSchedulerBootstrapJob` / `DbSchedulerSchemaInitJob` wire db-scheduler; `LostTaskScanJob` / `OrphanReArmJob` recover orphaned runs.
- **Search** — `FullTextSearchInitJob` opens the Lucene indices at boot and rebuilds a short memory index; `SearchIndexRebuildJob` rebuilds the other short ones once JClaw answers; `ShutdownJob` commits + closes them on stop.
- **Cleanup** — `TaskCleanupJob`, `EventLogCleanupJob` (+`EventLogFlushJob`), `LatencyMetric*Job`, `ConversationQueueEvictionJob`, `BrowserCleanupJob`, `SubagentOrphanRecoveryJob`.
- **Startup/probes** — `DefaultConfigJob` (seeds `Config` + main agent), `ToolRegistrationJob`, `McpStartupJob`, `TokenizerCalibrationJob`, plus reachability probes (`OllamaLocalProbeJob`, `LmStudioProbeJob`, `TesseractProbeJob`) and a price refresh job (`LiteLlmPriceRefreshJob`).

### Channel adapters (`app/channels/`)

`Channel` interface + `ChannelRegistry` dispatch, with adapters for **Web**, **Slack** (HTTP webhook + Socket Mode), **Telegram** (long-polling + webhook), and **WhatsApp** (Cloud API *and* WhatsApp-Web via the Cobalt library). The `WEB` channel persists replies to `message` and streams them to the frontend over SSE rather than pushing outbound. Per-channel access policies, approval callbacks, inbound parsers, markdown formatters, and streaming sinks live alongside each adapter.

### SSE notification bus (`services.NotificationBus` + `ApiEventsController`)

Single server-push pipe multiplexed over `/api/events`. Controllers publish typed events (e.g. `skill.promoted`, streaming tokens); the frontend's `useEventBus` singleton dispatches to subscribers.

### Per-conversation queue (`services.ConversationQueue`)

Serializes message processing per conversation to prevent state corruption under concurrent inbound messages, with eviction of stale entries (`ConversationQueueEvictionJob`). A message arriving mid-turn waits, unless it may stop the turn answering its own sender (by default on Telegram and Slack, by the connection's setting on WhatsApp); on Telegram, Slack and WhatsApp a sender's waiting messages then run as one turn, elsewhere each runs alone.

### Local ML sidecars (`app/services/{transcription,tts,imagegen,videogen}/`)
Seven on-demand Python daemons on loopback provide capability the JVM cannot: ASR (9529), diarization (9530), image (9527), TTS (9531), video (9528), stealth (9532), fetch (9533). `services.LocalSidecarDaemon` is the shared spawn/drain/health-poll/stop mechanism for every sidecar manager; ASR, diarize and TTS add dedicated clients over `services.sidecar.SidecarHttpClient`. One inference at a time per daemon — concurrent callers get `409` and queue on a JVM-wide fair lock. Nothing silently degrades: a missing sidecar or prerequisite surfaces an actionable error (JCLAW-614). Full detail in [architecture-sidecar.md](architecture-sidecar.md).

### Transcription & diarization (`app/services/transcription/`)
Every uploaded audio attachment gets a text transcript before it reaches the LLM, so text-only models see the content (audio-capable models still receive native audio). Speaker attribution runs through the `diarize_audio` tool on either of two paths: an audio-capable **cloud** chat model, or the fully **on-device** pyannote sidecar whose speaker turns `DiarizationFusion` fuses with the ASR transcript by time. The local path adds optional per-turn emotion from a separate SER pass.

### Speech & voice (`app/services/tts/`, `VoiceController`)
Text-to-speech has two engines: an **in-JVM sherpa-onnx** path (fastest, ~0.9 s first chunk) and the **TTS sidecar** for higher-quality/voice-cloning models. Voice mode is a duplex **WebSocket** at `/api/voice` (`VoiceController.socket`) — one of two WS routes, beside `/api/chrome-bridge/socket`; everything else is REST or SSE.

### Printing (`app/tools/PrinterTool.java`)
JVM-native end to end via `jipp` (IPP) and `jmdns` (mDNS discovery) — no CUPS, no `lp`, no OS print stack, so behaviour is identical on macOS, Linux and Windows and works in a container with no print subsystem. Job options are read from the target device rather than a built-in list. Off by default for every agent: paper comes out of a device in someone's room and there is no undo.

### ACP subagent harnesses (`app/services/` + `ApiAcpHarnessController`)
Beyond in-process subagents, JClaw can delegate to **external coding harnesses** over the Agent Client Protocol (`acp-core`) — Claude Code, Codex, Gemini, opencode and custom binaries, detected by probe. `acp_allowed` on `Agent` gates the spawn privilege.

### Apps (`ApiAppsController`, `ApiAppInvokeController`, `AppOriginGate`)
Hosted static mini-apps under `public/apps/<slug>/`, discovered by filesystem scan. An app may invoke exactly one scoped agent through `POST /api/apps/{slug}/invoke`, gated by `AppOriginGate`.

### Evals (`evals/`, `ApiEvalsController`, `EvalSuiteConformanceTest`)
Agent-behaviour datasets in `evals/suites/<id>.json` with deterministic pass criteria. Validating and scoring are **offline** — no backend, no model call, no DB — and the test suite validates the dataset via `EvalSuiteConformanceTest`, so a malformed suite fails the build. Each run records a content fingerprint (`tool-selection@6e7927aeefe4`) covering case inputs and checks but not prose, so comparing two runs with differing fingerprints says so before printing anything. `--capture` is the exception: it drives real agent turns, needs the backend, and spends model calls. Capture leaves no conversation, history or memories and is excluded from the Chat Performance histograms — but tool **side effects are real**, which is why sweeps target `__evaltest__`, an agent for which every tool is opt-in and whose grants are rewritten per suite from `requiredTools`.

## Cross-cutting concerns

- **Auth** — Cookie-session via `AuthCheck @Before` is the primary gate; the in-process `jclaw_api` tool authenticates with a Bearer `ApiToken`. Webhook controllers carry no `AuthCheck`. Missing/invalid session returns **401**; genuine authorization failures return **403**.
- **Transactions** — `services.Tx.run(...)` wraps `JPA.withTransaction` and no-ops if already inside a transaction. Always re-fetch entities after a nested `Tx.run` to avoid detached instances.
- **Logging** — `log4j2.xml` (dev) / `log4j2-prod.xml` (prod) / `log4j2-test.xml` (test). Structured application events written to the `event_log` table via `EventLogger`.
- **Metrics** — JVM-local `HdrHistogram` buckets keyed by segment (reset on JVM restart, by design); durable cost aggregated from persisted `Message.usageJson`.
- **JSON** — single `GsonHolder.GSON` with `serializeNulls` and a custom `Instant` adapter (avoids JDK 25 `setAccessible` refusal).
- **Outbound HTTP** — single **OkHttp 5** stack via `utils.HttpFactories` (`llmStreamingGuarded` / `llmSingleShot` / `general`), sharing two connection pools (LLM 64-slot, general 32-slot). `utils.SsrfGuard` adds a per-request DNS allow-list for tool-fetched URLs.
- **MIME types** — `mimetype.*` keys in `application.conf` merge into `play.libs.MimeTypes` at startup.

## Testing strategy

- JUnit 6 under `test/` — a mix of Play `UnitTest` and `FunctionalTest`. Test DB: H2 in-memory (`%test.db.url`).
- `./gradlew test` (NOT `play test` — the latter is interactive and requires a browser) runs tests headless on the play1 fork's JUnit Platform runner, one class at a time in each of its `play1 { testJvms }` JVMs.
- Lucene-touching tests open, wipe and close the index through `LuceneTestIndex` (the index is JVM-global).
- `Jenkinsfile` parallelizes backend tests with frontend Vitest in the `Test` stage; JaCoCo coverage feeds SonarQube.

## Known constraints & caveats

- `jpa.ddl=update` is used in production (explicit tradeoff — H2 file storage). Column-type changes and renames still need manual intervention.
- The Lucene index is derived from DB rows (a short one is rebuilt after a boot); a hard crash can lose at most one commit-interval (`jclaw.search.commitIntervalSeconds`, default 30s) of unsynced segments.
- `ConversationQueue` state is in-process only — multi-instance deployment would need external coordination.
- In-memory latency metrics reset on JVM restart — intentional; not a Prometheus backend.
- Caffeine L2 cache is in-process — fine for the single-process install; multi-pod would need a distributed JCache provider.
