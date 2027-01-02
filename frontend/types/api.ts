import type { MessageRoute, MessageUsage } from '~/utils/usage-cost'

/** An LLM agent configured in the system. */
export interface Agent {
  id: number
  name: string
  /** Operator-supplied short description of the agent's purpose (max 255 chars), or null when unset. */
  description?: string | null
  modelProvider: string
  modelId: string
  enabled: boolean
  isMain: boolean
  /** Persisted reasoning-effort level ("low" | "medium" | "high" | provider-specific), or null when reasoning is off. */
  thinkingMode: string | null
  /** True when the selected provider has an API key configured (populated by GET /api/agents). */
  providerConfigured?: boolean
  /** JCLAW-465: effective per-agent content-compression enable (main on, custom off by default). */
  compressionEnabled: boolean
  /** JCLAW-463: effective per-type sub-toggles (master AND per-type, both default on under the master). */
  compressionJson: boolean
  compressionCode: boolean
  /** JCLAW-464: effective Text sub-toggle + the text-compression aggressiveness ratio (0–1, default 0.3). */
  compressionText: boolean
  compressionTargetRatio: number
  /** JCLAW-500: whether this agent may spawn subagents under the external ACP harness (runtime=acp). The main agent is always allowed; custom agents need this grant. */
  acpAllowed: boolean
  /** JCLAW-534: per-agent memory auto-capture enable (on by default). */
  memoryAutocaptureEnabled: boolean
  /** JF-1157: off, the agent's model is sent pictures as if it had no vision. */
  visionEnabled: boolean
  /** JF-1157: off, a picture the model is not sent reaches it as a note, never as a caption. */
  captionsEnabled: boolean
  /** JF-1159: off, the agent's model is sent voice notes and audio files as if it had no audio. */
  audioEnabled: boolean
  /** JF-1159: off, a voice note the model is not sent reaches it as a note, never as a transcript. */
  transcriptionEnabled: boolean
  /** JF-1160: off, the agent's model is sent videos as if it had no video. */
  videoEnabled: boolean
  /** JF-1160: off, a video the model is not sent reaches it as a note, and never goes to the video or caption model. */
  videoInterpretationEnabled: boolean
  /** JCLAW-534: true when the extractor model is inherited from the agent's default model (no override set). */
  memoryAutocaptureModelInherited: boolean
  /** JCLAW-534: effective extractor provider/model — the agent's default when inherited, else the override. */
  memoryAutocaptureProvider: string
  memoryAutocaptureModel: string
  /** JF-239: true when compaction summaries are written by the agent's own model (no override set). */
  compactionModelInherited: boolean
  /** JF-239: effective compaction provider/model — the agent's own when inherited, else the override. */
  compactionProvider: string
  compactionModel: string
  /** JCLAW-1190: where a turn goes when the primary's breaker refuses it; both null means no fallback. */
  fallbackProvider: string | null
  fallbackModelId: string | null
  /** A service agent works for whoever is speaking: its workspace has no USER.md or BOOTSTRAP.md. */
  serviceAgent: boolean
}

/** A bot JClaw could not connect: since when, why the last try failed, and whether JClaw tries again by itself. */
export interface BotOffline {
  since: string
  reason: string
  retrying: boolean
}

/**
 * One Telegram bot-agent-user binding, as surfaced by
 * {@code GET /api/channels/telegram/bindings}. The full bot token and webhook
 * secret are never returned by the API. {@link hasWebhookSecret} lets the UI
 * render a "leave blank to keep existing" hint when editing a webhook binding.
 */
export interface TelegramBindingSummary {
  id: number
  agentId: number | null
  agentName: string | null
  telegramUserId: string
  transport: string
  /** Editable public base (scheme + host, no path) Telegram reaches this instance
   *  at, e.g. https://host.tailnet.ts.net. The fixed path + id are appended
   *  to form the full webhook URL. Null for polling bindings. */
  webhookBaseUrl: string | null
  hasWebhookSecret: boolean
  /**
   * Full webhook URL JClaw registers with Telegram (JCLAW-338/339):
   * base + /api/webhooks/telegram/{id}. Non-null only for a WEBHOOK
   * binding that has both a public base and a secret.
   */
  effectiveWebhookUrl: string | null
  enabled: boolean
  createdAt: string | null
  updatedAt: string | null
  /** Set while an enabled polling bot is not connected. */
  offline: BotOffline | null
}

/**
 * One Slack bot-agent binding, as surfaced by
 * {@code GET /api/channels/slack/bindings} (JCLAW-441). The bot token, signing
 * secret, and app token are never returned — only the presence flags
 * {@link hasSigningSecret} / {@link hasAppToken}. {@link effectiveRequestUrl} is
 * the full Events API Request URL (base + /api/webhooks/slack/{id}) the operator
 * pastes into the Slack app; non-null only for an HTTP binding with a public base.
 */
export interface SlackBindingSummary {
  id: number
  agentId: number | null
  agentName: string | null
  ownerUserId: string | null
  /** HTTP (Events API webhook) or SOCKET (Socket Mode). */
  transport: string
  /** Editable public base (scheme + host, no path) Slack reaches this instance
   *  at for the Events API. The fixed path + id are appended. Null for SOCKET. */
  webhookBaseUrl: string | null
  effectiveRequestUrl: string | null
  hasSigningSecret: boolean
  hasAppToken: boolean
  /** The bot's own user id, cached from auth.test — used for the self-loop guard
   *  and shown in the health probe. Null until a successful probe. */
  botUserId: string | null
  teamId: string | null
  enabled: boolean
  replyToMode: string | null
  createdAt: string | null
  updatedAt: string | null
  /** JCLAW-458: non-blocking warning returned on create/update when the bot token can't list
   *  channels for name-based delivery (missing channels:read/groups:read). Null when fine, and
   *  absent on the list endpoint (computed only on save). */
  deliveryScopeWarning?: string | null
  /** Set while an enabled Socket Mode bot is not connected. */
  offline: BotOffline | null
}

/** JCLAW-1410: whether a Cloud API binding's Meta app is subscribed to the number's
 *  WhatsApp Business Account — without it Meta delivers no webhook. Identifiers only. */
export interface WhatsAppSubscriptionState {
  bindingId: number
  state: 'SUBSCRIBED' | 'NOT_SUBSCRIBED' | 'UNKNOWN' | 'NOT_APPLICABLE'
  wabaId: string | null
  appId: string | null
  reason: string | null
}

/** JCLAW-1412: this month's replies for a Cloud API number, as Meta's pricing analytics
 *  count them, against Meta's monthly free allowance. Counts are null unless COUNTED. */
export interface WhatsAppUsageState {
  bindingId: number
  state: 'COUNTED' | 'UNKNOWN' | 'NOT_APPLICABLE'
  year: number
  month: number
  replies: number | null
  billed: number | null
  allowance: number
  reason: string | null
}

/** One WhatsApp presence bound to one agent (JCLAW-444). The transport picks the
 *  integration stack: CLOUD_API (official Cloud API) or WHATSAPP_WEB (unofficial
 *  QR-paired Cobalt, ban-warned). Secrets are write-only — only presence flags
 *  come back. */
export interface WhatsAppBindingSummary {
  id: number
  agentId: number | null
  agentName: string | null
  /** CLOUD_API or WHATSAPP_WEB. */
  transport: string
  /** Cloud-API phone number id (an identifier, not a secret). Null for
   *  WHATSAPP_WEB (paired later) and until set. */
  phoneNumberId: string | null
  hasAccessToken: boolean
  hasAppSecret: boolean
  hasVerifyToken: boolean
  /** JCLAW-445: Meta's verified business name, populated after a successful
   *  Graph verify probe on save. Cloud-API only; null until verified. */
  verifiedName: string | null
  /** JCLAW-445: Meta's human-readable phone number (e.g. +1 555-…). Cloud-API
   *  only; null until verified. */
  displayPhoneNumber: string | null
  /** JCLAW-445: pre-approved template name used for replies sent outside
   *  WhatsApp's 24-hour customer-service window. Cloud-API only; null when unset. */
  templateName: string | null
  /** JCLAW-445: BCP-47 language for {@link templateName}, e.g. en_US. */
  templateLanguage: string | null
  /** JCLAW-425: Cloud-API proactive-send recipient (E.164) — the agent's
   *  per-agent outbound destination when a `message(channel="whatsapp")` has no
   *  explicit target and no live conversation peer. An identifier, not a secret.
   *  Cloud-API only (WhatsApp-Web uses its owner number, else its paired number); null when unset. */
  defaultTarget: string | null
  /** JCLAW-1408: WhatsApp-Web DM owner (E.164, `+<digits>`); null when unset. */
  ownerNumber: string | null
  /** JF-1823: whether a new message stops the reply to its sender's last one; otherwise it waits. */
  newMessageInterrupts: boolean
  enabled: boolean
  createdAt: string | null
  updatedAt: string | null
  /** JCLAW-1411: ISO time Meta last refused or failed to deliver a reply; null when never. */
  lastDeliveryFailureAt: string | null
  /** JCLAW-1411: Meta's error code for that failure; null when Meta gave none. */
  lastDeliveryFailureCode: number | null
  /** JCLAW-1411: Meta's error title for that failure; null when Meta gave none. */
  lastDeliveryFailureTitle: string | null
}

/** A side conversation's parent (JF-233); one that was deleted keeps the title it had when the side started. */
export interface SideParent {
  id: number
  title: string
  deleted: boolean
}

/** A tag on the caller's conversations and how many carry it (`GET /api/conversations/tags`, most used first). */
export interface ConversationTagCount {
  tag: string
  count: number
}

/** One end of a conversation's link. `implicit` marks a side conversation's link to the one it started from, which
 *  is not stored and cannot be removed. */
export interface ConversationLink {
  id: number
  name: string | null
  agentName: string
  channel: string
  lastActivity: string
  implicit: boolean
}

/** A set of linked conversations (`GET /api/conversations/groups`), labelled by its oldest member's name. */
export interface ConversationGroup {
  label: string
  size: number
  lastActivity: string
  conversations: Conversation[]
}

/** A conversation between a user and an agent. */
export interface Conversation {
  id: number
  agentId: number
  preview: string | null
  channelType: string
  agentName: string
  peerId: string | null
  messageCount: number
  createdAt: string
  updatedAt: string
  /** Operator-set favorite marker, filterable from the list's filter bar with
   *  `starred:true`. Optional for backwards-compat; absent → treat as false. */
  starred?: boolean
  /** Operator-set pin. Pinned conversations render in their own section above
   *  the paginated list, capped at 10. Optional for backwards-compat; absent →
   *  treat as false. */
  pinned?: boolean
  /** Conversation-scoped model override (JCLAW-108). Null when the conversation inherits the agent default. */
  modelProviderOverride?: string | null
  /** Companion to modelProviderOverride — see type docs above. */
  modelIdOverride?: string | null
  /** Conversation-scoped thinking override (JCLAW-1196): null inherits the agent default,
   *  'off' turns reasoning off, otherwise an effort level. */
  thinkingModeOverride?: string | null
  /** JCLAW-267: parent Conversation id when this row is the child end of a
   *  session-mode subagent spawn. The sidebar uses this to render a
   *  "subagent of parent N" hint so operators can distinguish delegated
   *  runs from user-initiated chats at a glance. Null/absent for top-level
   *  conversations. */
  parentConversationId?: number | null
  /** JF-233: the conversation `/side` started this one from, present only on a side conversation. */
  sideOf?: SideParent
  /** JF-233: the last row a side copied from its parent; rows up to this id are inherited. Null when none were. */
  sideInheritedThrough?: number | null
  /** Number of SessionCompaction rows for this conversation. Surfaced in
   *  the chat-header context meter so the operator can tell whether the
   *  displayed "current context" reading reflects a fresh prompt or a
   *  post-compaction prefix (and how many times the conversation has been
   *  compacted). Optional for backwards-compat; absent → treat as 0. */
  compactionCount?: number
  /** JF-1028: the conversation's tags, normalized and sorted. Absent on rows from before tags → none. */
  tags?: string[]
  /** JF-1029: how many stored links the conversation has. A side conversation's link to its origin is not counted; `links` lists it. */
  linkCount?: number
  /** JF-1029: the conversation's links, on the single-conversation read only. */
  links?: ConversationLink[]
  /** Rows saved for the conversation, counted at read; `messageCount` stores the same number for the list. Absent → 0. */
  messageRowCount?: number
  /** Rows the operator sent (role user), shown beside `messageRowCount` in the context meter. Absent → 0. */
  userPromptCount?: number
  /** JCLAW-1569: the agent's current list from its `checklist` tool; absent when it has set none. */
  checklist?: ChecklistItem[]
  /** JF-1189: a turn owns the conversation as the row was read, as the chat's Stop shows. Absent → false. */
  running?: boolean
  /** JF-1189: when the running turn took the conversation (ISO-8601); absent while none runs, and while a restart's notice holds it. */
  runningSince?: string
  /** How many items of its background work are going: runs running that no turn waits for, scrape jobs waiting or running (JF-1193). */
  backgroundGoing?: number
  /** JF-715: how many questions wait on the operator in it, self-edit requests and MCP forms alike. Absent → 0. */
  questionsWaiting?: number
  /** JF-715: when the soonest of those questions lapses unanswered (ISO-8601); absent while none waits. */
  waitingUntil?: string
}

/** One summary stored for a conversation's older messages (GET /api/conversations/{id}/compactions). */
export interface ConversationCompaction {
  id: number
  /** How many messages it summarized. */
  rows: number
  summaryTokens: number
  /** `provider/model` that wrote it. */
  model: string
  summary: string
  compactedAt: string
  /** When the first and last summarized messages were written; absent on summaries too old to have been dated. */
  coversFrom?: string | null
  coversTo?: string | null
  /** The summary this one was merged into, once it was. */
  mergedIntoId?: number | null
  /** `live` while the agent reads it, `merged` once folded into another, `reset` once a `/reset` set it aside. */
  status: 'live' | 'merged' | 'reset'
}

/** One step of the agent's `checklist` tool. */
export interface ChecklistItem {
  content: string
  status: 'pending' | 'in_progress' | 'completed'
  /** Present-progressive form shown while the step is in progress ("Running tests"). */
  activeForm: string
}

/**
 * JCLAW-170: one structured search-result row, shipped by the backend
 * alongside the LLM-visible markdown so the chat UI can render clickable
 * chips with favicons. Every field is nullable since older search providers
 * may not always populate all of them and the UI has to be defensive.
 */
export interface ToolCallResultChip {
  title: string | null
  url: string | null
  snippet: string | null
  faviconUrl: string | null
}

/** JCLAW-170: structured result payload attached to a tool call. For
 *  {@code web_search}, carries a list of {@link ToolCallResultChip}s the UI
 *  renders as clickable result chips. Absent for tools that don't emit a
 *  structured view. */
export interface ToolCallResultStructured {
  provider?: string | null
  results?: ToolCallResultChip[]
  /** JCLAW-1272: the background job a {@code web_scrape} call with {@code background: true} queued. */
  scrapeJob?: ScrapeJobRef | null
  /** A call to an MCP tool with a view (MCP Apps), which the web chat draws in a frame. */
  mcpApp?: McpAppCall | null
}

/**
 * One MCP Apps tool call as its result carries it: the server, the tool, the {@code ui://} page that
 * draws it, and the arguments and whole {@code CallToolResult} the page receives.
 */
export interface McpAppCall {
  server: string
  tool: string
  resourceUri: string
  arguments: Record<string, unknown>
  result: Record<string, unknown>
}

/** A titled choice of an MCP form field: {@code oneOf} for a single select, {@code anyOf} for a multi-select's items. */
export interface McpElicitationOption {
  const?: unknown
  title?: unknown
}

/** One field of an MCP server's form, as its {@code requestedSchema} declares it; the form is flat. */
export interface McpElicitationField {
  type?: string
  title?: string
  description?: string
  format?: string
  enum?: unknown[]
  oneOf?: McpElicitationOption[]
  items?: { type?: string, enum?: unknown[], anyOf?: McpElicitationOption[] }
  minimum?: number
  maximum?: number
  minLength?: number
  maxLength?: number
  minItems?: number
  maxItems?: number
  default?: unknown
}

/** A form an MCP server is waiting on the operator to answer in a web-chat conversation (MCP elicitation). */
export interface McpElicitation {
  id: string
  conversationId: number
  /** The tool call that waits on the form, by which the progress line tells it from the turn's calls still running. */
  toolCallId: string | null
  server: string
  message: string
  requestedSchema: { type?: string, properties?: Record<string, McpElicitationField>, required?: string[] }
  /** ISO instant after which JClaw cancels the request. */
  expiresAt: string
}

/** A folder directly in JClaw's checkout that an approved self-edit run may write. */
export interface JclawEditFolder {
  /** The bare name, with no trailing slash. */
  name: string
  /** What besides the run reads or runs the folder's files, where something does. */
  usedOutside: string | null
}

/**
 * A coding run waiting for the operator's approval to edit JClaw's own files (JF-339), as
 * {@code GET /api/subagents/jclaw-edits} lists it and the {@code codingrun.jclawedit} event carries it.
 */
export interface JclawEditRequest {
  id: string
  conversationId: number
  /** The transcript record's message id, or null where it could not be written. */
  recordId: number | null
  /** The {@code subagent_spawn} call that waits on it. */
  toolCallId: string | null
  /** One key for every request its turn raised, which {@code ordinal} numbers from 1. */
  turn: string
  ordinal: number
  agent: string
  task: string
  harness: string
  harnessName: string
  command: string
  /** JClaw's application folder, as an absolute path. */
  checkout: string
  writable: JclawEditFolder[]
  /** What the run reads but never writes, relative to the checkout: a folder ends in a slash, a file does not. */
  readOnly: string[]
  /** How many other paths Git ignores in the checkout the run reads but never writes, stated in one line. */
  ignoredReadOnly: number
  /** The folders Git ignores that the run writes in place, its test results, relative to the checkout with a trailing slash. */
  ignoredWritable: string[]
  /** Folders inside the checkout the run may neither read nor write, relative to it. */
  hidden: string[]
  hiddenOutside: string[]
  /** What the run writes outside the checkout, as absolute paths: on macOS its harness's state and the temp folders. */
  writableOutside: string[]
  /** The secrets in the home folder the run may neither read nor write, relative to that folder. */
  hiddenHome: string[]
  /**
   * Whether the run works on JClaw as a developer does, unless acp.sandbox is Every run (JF-1248): it writes
   * all but the hidden folders, outside the checkout too, so writableOutside and hiddenHome are empty.
   */
  developer: boolean
  raisedAt: string
  expiresAt: string
}

export type JclawEditRecordState = 'pending' | 'approved' | 'start_failed' | 'declined' | 'lapsed' | 'not_asked'

/** The metadata of a {@code self_edit_approval} record, the transcript's account of one request (JF-339). */
// A type, not an interface, so it fits Message.metadata's Record<string, unknown>.
export type JclawEditRecordMetadata = {
  state: JclawEditRecordState
  /** Why it lapsed ({@code deadline}, {@code stopped}, {@code restart}) or was not asked ({@code outside_content}, {@code sandbox}, {@code not_confinable}, {@code not_web_chat}, {@code linux}, {@code dev_mode}, {@code not_git_checkout}). */
  reason?: string
  /** Why an approved run did not start, in the operator's words; or why no sandbox starts, or why the one here cannot confine the run. */
  detail?: string
  /** Where a not_web_chat turn came from: telegram, slack, whatsapp, voice, app or api. */
  origin?: string
  requestId?: string
  task?: string
  agent?: string
  harness?: string
  harnessName?: string
  raisedAt?: string
  deadline?: string
  answeredAt?: string
  runId?: number
  turn?: string
  ordinal?: number
  toolCallId?: string | null
}

/** The job a background {@code web_scrape} call started, as its tool result names it. */
export interface ScrapeJobRef {
  id: number
  url: string
  /** Workspace folder of the run the call started, or pointed to. */
  folder: string
  /** That run's number; absent from a result saved before a scrape had versions. */
  version?: number
}

/** JCLAW-1272: the state of a scrape's run. After one of the last three it can run again; PAUSED and INTERRUPTED resume. */
export type ScrapeJobState = 'PENDING' | 'RUNNING' | 'PAUSED' | 'INTERRUPTED' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'

/**
 * One background scrape, as {@code GET /api/scrape-jobs} returns it (JCLAW-1272): the run going on, or the last one,
 * beside the latest version, whose pages and file open unless a request names another (JF-1829).
 */
export interface ScrapeJob {
  id: number
  agentId: number
  agentName: string
  conversationId: number | null
  url: string
  state: ScrapeJobState
  /** Pages attempted, whatever their outcome. */
  pagesRead: number
  /** Pages whose content was retrieved. */
  pagesFetched: number
  pagesDiscovered: number
  stopReason: string | null
  errorMessage: string | null
  summary: string | null
  folder: string
  /** Workspace path of the file combining every page of the run, once it exists. */
  combinedFile: string | null
  /** The {@code web_scrape} arguments the run goes by. */
  options: ScrapeJobOptions
  /** Time the run has spent running, its pauses left out; what its time limit counts. */
  runtimeSeconds: number
  /** Times a stopped app left the run going since it was last resumed. */
  interruptions: number
  /** Where the run went out, a proxy's address or "direct"; null for one from before that was recorded. */
  egress: string[] | null
  /** When the scrape was first asked for. */
  createdAt: string
  /** When this run was asked for. */
  askedAt: string
  startedAt: string | null
  completedAt: string | null
  /** The number this run's version has or will have; not the count of versions. */
  runNumber: number
  versionCount: number
  /** Null while no run has left a version: a first run that has not ended, or runs that read no page. */
  latest: ScrapeVersion | null
  /** Null while the operator has not asked for its pages to be searchable. */
  index: ScrapeJobIndex | null
}

/** How far the index of a scrape's latest version is (JF-1830). */
export interface ScrapeJobIndex {
  state: 'INDEXING' | 'INDEXED' | 'FAILED'
  /** The version a search reads; null unless INDEXED. */
  version: number | null
  pages: number
  /** Pages of it whose file was gone, or could not be read, when it was indexed. */
  leftOut: number
  error: string | null
}

export interface ScrapeSearchHit {
  pageId: number
  /** The page's place in the list of pages. */
  pageIndex: number
  url: string
  /** The page's text around the first word that matches. */
  snippet: string
}

/** What {@code GET /api/scrape-jobs/{id}/search} finds, the best match first. */
export interface ScrapeSearchResult {
  version: number
  hits: ScrapeSearchHit[]
  /** Pages that matched and whose file was deleted since they were indexed. */
  filesGone: number
  /** More pages match than are listed. */
  more: boolean
}

/** What the New scrape form says of the scrape that has its address already. */
export type ScrapeWithAddress = Pick<ScrapeJob, 'id' | 'url' | 'agentName' | 'state'>

/** What one ended run of a scrape read, as {@code GET /api/scrape-jobs/{id}/versions} lists them, the latest first. */
export interface ScrapeVersion {
  /** Stays the same wherever the version is moved. */
  number: number
  latest: boolean
  state: Extract<ScrapeJobState, 'SUCCEEDED' | 'FAILED' | 'CANCELLED'>
  pagesRead: number
  pagesFetched: number
  pagesDiscovered: number
  stopReason: string | null
  errorMessage: string | null
  summary: string | null
  folder: string
  /** Workspace path of the file combining its pages; null when it is gone. */
  combinedFile: string | null
  /** Its files were deleted from the workspace; the list of its pages is still there. */
  filesMissing: boolean
  options: ScrapeJobOptions
  runtimeSeconds: number
  egress: string[] | null
  askedAt: string
  startedAt: string | null
  completedAt: string | null
  /** The id it had as a scrape of its own, before an upgrade made one scrape of each address. */
  formerId: number | null
}

/** One run as the pages show it, whether a version holds it or not. */
export type ScrapeRun = Omit<ScrapeVersion, 'state' | 'latest' | 'formerId'> & {
  state: ScrapeJobState
  /** Only on the last run: a version does not keep it. */
  interruptions?: number
}

/** The body of {@code POST /api/scrape-jobs/{id}/versions/{number}/move}. */
export interface ScrapeVersionMove {
  /** 0 makes it the latest. */
  to: number
  /** The versions' numbers in the order the page shows them. */
  order: number[]
}

export interface ScrapeJobOptions {
  url: string
  maxPages: number
  maxDepth: number
  maxMinutes: number
  sameHostOnly: boolean
  respectRobots: boolean
  seedFromSitemap: boolean
  language: string
  format: 'markdown' | 'text' | 'json'
  extract?: Record<string, string>
  metadata: boolean
}

/** One page a scrape job attempted, in the order it read them. */
export interface ScrapeJobPage {
  id: number
  /** 1-based position in fetch order; the polling cursor. */
  index: number
  url: string
  depth: number
  servedBy: string
  outcome: 'FETCHED' | 'BLOCKED' | 'FAILED'
  reason: string | null
  chars: number
  hasContent: boolean
  fetchedAt: string
}

export interface ScrapeJobPageContent {
  id: number
  url: string
  format: 'markdown' | 'text' | 'json'
  content: string
}

/**
 * JCLAW-170: one tool invocation the assistant made during the turn.
 * Populated both live (via the {@code tool_call} SSE frame) and on
 * conversation reload (from persisted {@code Message.toolCalls}
 * plus the corresponding {@code tool_result_structured} row keyed by
 * {@code id}). {@code icon} is the registry's semantic icon key ({@code
 * "search"}, {@code "folder"}, etc.) that the chat UI maps to a Heroicon.
 */
export interface ToolCall {
  id: string
  name: string
  icon: string
  arguments: string
  resultText?: string | null
  resultStructured?: ToolCallResultStructured | null
  /** What the model wrote in the round, on that round's first call only; shown above the call. */
  roundText?: string | null
  /** Client-only: whether this individual tool call's body (chip grid or
   *  result text) is expanded under the per-call header (JCLAW-170). */
  _expanded?: boolean
  /** Client-only: the call has started in the open turn and not yet ended. */
  _running?: boolean
  /** Client-only: listed from its start, its round not yet saved, so no self-edit record hangs under it. */
  _unsaved?: boolean
}

/** Persisted attachment metadata surfaced under user messages on conversation
 *  reload (JCLAW-279). The {@code uuid} is the opaque client key for the
 *  {@code GET /api/attachments/{uuid}} download endpoint. */
export interface MessageAttachment {
  uuid: string
  originalFilename: string
  mimeType: string
  sizeBytes: number
  /** One of IMAGE, AUDIO, VIDEO, FILE — drives inline-vs-download disposition on the server. */
  kind: 'IMAGE' | 'AUDIO' | 'VIDEO' | 'FILE'
  /** JCLAW-227: true when produced by the generate_image tool rather than uploaded by the user. */
  generated?: boolean
  /** JCLAW-227: JSON metadata (prompt, model, provider) for a generated image; absent for uploads. */
  generationMetadata?: string
  /** JCLAW-234: id of the VideoGenerationJob backing a generated-video placeholder; the chat polls
   *  /api/videogen/jobs?ids= for its status. Absent for every non-video attachment. */
  generationJobId?: number
  /** JCLAW-209: true once the bytes have been deleted from the workspace. The record is retained so
   *  the chip can show a "deleted from workspace" marker; the file (and inline preview) is gone. */
  deleted?: boolean
}

/** An image's size in pixels, as its file gives it. */
export interface ImageSize {
  width: number
  height: number
}

/**
 * JCLAW-270: structured payload carried in {@link Message.metadata} when
 * {@code messageKind === 'subagent_announce'}. Surfaced by the backend
 * from the persisted async-spawn completion card.
 */
export interface SubagentAnnounceMetadata {
  /** The id of the SubagentRun audit row this announce closes. */
  runId: number
  /** Short display name the parent supplied at spawn time (may be empty). */
  label: string
  /** Terminal status — one of COMPLETED, FAILED, TIMEOUT. Updates here when
   *  the server adds a new terminal status. */
  status: 'COMPLETED' | 'FAILED' | 'TIMEOUT'
  /** Child's final reply (or error message), truncated to 4000 chars
   *  with an ellipsis marker. Full reply available at
   *  /conversations/{childConversationId}. */
  reply: string
  /** Id of the child Conversation row — drives the "View full" link. */
  childConversationId: number
  /** JCLAW-291: child's underlying reply was cut off by max_tokens. The
   *  announce card surfaces a "Reply was truncated by the model" marker
   *  when this is true. Distinct from the 4000-char display cap above —
   *  this means the child's full output ran short, not just that the
   *  display version was clipped. Absent when false. */
  truncated?: boolean | null
}

/** What a web reply quotes; the server maps the kind to the label the agent reads (JCLAW-1299). */
export type ChatQuoteKind = 'assistant' | 'user' | 'delivered' | 'reminder' | 'side_answer'

export interface ChatQuote {
  kind: ChatQuoteKind
  text: string
  /**
   * The conversation the quoted message was shown in. The server reads a quote of the chat's own turns as that chat's
   * text only when this names the conversation the reply runs in, and marks the conversation otherwise (JF-784).
   */
  conversationId?: number | null
}

/** One of the operator's prompts, as `GET /api/conversations/{id}/outline` lists it (ConversationOutline.Prompt). */
export interface OutlinePrompt {
  /** The USER row's message id, the jump's target. */
  id: number
  /** Its 1-based position among every row of the conversation. */
  row: number
  createdAt: string
  /** When it arrived, for a prompt that waited in the queue; `createdAt` is then when it ran. */
  receivedAt: string | null
  /** Its first line as plain text; empty for a prompt of attachments only. */
  line: string
  /** Its words without a quoted reply's quote, as plain text with their line breaks, cut at 4,000 characters. */
  text: string
  attachments: string[]
}

/** A topic a summary model named over a stretch of the conversation (ConversationOutline.Topic, JF-691). */
export interface OutlineTopic {
  id: number
  heading: string
  /** The 1-based row its first remaining row is at; topics run on from one another, the first from row 1. */
  from: number
  to: number
  /** Its first remaining row's message id, the heading's jump target. */
  firstId: number
  /** Its last remaining row's message id. */
  lastId: number
}

/**
 * Why no topic headings come (M1-47): the model that failed, the agent's Compaction model, that model and the agent's own
 * model it fails over to, the router's summarize class or the agent's own model, or `none` when the agent has no model
 * to ask.
 */
export type OutlineUnavailable = 'compaction' | 'compaction_and_agent' | 'router' | 'agent' | 'none'

/** `GET /api/conversations/{id}/outline` (ConversationOutline.Outline). */
export interface ConversationOutline {
  /** Every row of the conversation. */
  rows: number
  /** Its newest row's id, 0 for none: a row the page holds past it is one this outline has not counted. */
  lastId: number
  /** The zone Settings shows times in. */
  timezone: string
  prompts: OutlinePrompt[]
  /** In order; every prompt after the last one's rows is under Latest. */
  topics: OutlineTopic[]
  /** A summary model is reading the next part now (M1-50). */
  summarizing: boolean
  unavailable: OutlineUnavailable | null
}

/** `GET /api/conversations/{id}/prompts` (SentPrompts.SentPrompt): a message the operator sent, whole, the newest first. */
export interface SentPrompt {
  text: string
  /** For one that waited in the queue, before it ran. */
  sentAt: string
}

/** A single message within a conversation. */
export interface Message {
  /** Server-assigned id. Absent on optimistic/streaming placeholders until the backend persists the row. */
  id?: number
  role: 'user' | 'assistant' | 'tool'
  content: string | null
  reasoning?: string | null
  /** On a round's first tool-call row: what the model wrote in that round, which hydration moves onto the call. */
  roundText?: string | null
  createdAt: string
  usage?: MessageUsage | null
  /** JCLAW-170: tool invocations on this assistant turn, hydrated from the
   *  persisted message thread on load and appended via SSE during streaming. */
  toolCalls?: ToolCall[]
  /** JCLAW-279: persisted attachments on a user turn. Absent for assistant
   *  and tool rows. */
  attachments?: MessageAttachment[]
  /** The size of each image the row shows that no earlier row of its page showed, by its address, percent-decoded. */
  imageSizes?: Record<string, ImageSize>
  /** JCLAW-267: inline-subagent-run marker. When set, the chat view folds
   *  consecutive messages sharing this id into a single collapsible
   *  nested-turn block. Null/absent for every non-inline-subagent message
   *  (the dominant case) — top-level turns and session-mode subagent
   *  children render normally. */
  subagentRunId?: number | null
  /** JCLAW-270: discriminator for structured non-LLM-confusing messages
   *  (e.g. async-spawn completion cards). When set, the chat view picks
   *  a kind-specific render path instead of the assistant/user bubble. */
  messageKind?: string | null
  /** JCLAW-270: kind-specific JSON metadata. For {@code messageKind ===
   *  'subagent_announce'} the shape is {@link SubagentAnnounceMetadata}. */
  metadata?: SubagentAnnounceMetadata | Record<string, unknown> | null
  /** JCLAW-291: model output was cut off by the provider's max_tokens budget
   *  (finish_reason = length / max_tokens). The chat view renders a small
   *  "Reply was truncated by the model" marker on rows where this is true,
   *  applied uniformly to assistant bubbles, async announce cards, and
   *  inline subagent block last messages. Absent on the wire when false
   *  (the dominant case). */
  truncated?: boolean | null
  /** Frontend-only key assigned to optimistic/streaming placeholders. */
  _key?: string
  /** Client-only: the quote an optimistic user row was sent with, until the stored text replaces it. */
  _quote?: ChatQuote
  /** Client-only: a row the server never saves (a refused send, a slash command's text), which no saved row may pair with. */
  _local?: boolean
  /** Client-only: an optimistic row whose send is unanswered; it may be queued, not saved, so nothing pairs with it yet. */
  _sending?: boolean
  /** Client-only: a bubble its turn's stop ended, which shows what streamed until the row the stop saved replaces it. */
  _stopped?: boolean
  /**
   * Client-only: on a turn's bubble, the init frame's id of the message its turn saved as it began, or, for a turn that
   * saved none, of the newest row saved before it began; the turn's own rows all come after it.
   */
  _answers?: number
  /** Client-only: whether the thinking/reasoning bubble is collapsed for this message. */
  thinkingCollapsed?: boolean
  /** Client-only: whether the tool-calls block is collapsed for this message (JCLAW-170). */
  toolCallsCollapsed?: boolean
  /** Client-only: elapsed stream thinking duration in ms, persisted only for the current render. */
  _thinkingDurationMs?: number | null
  /** Client-only: wall-clock ms when the current assistant stream began producing reasoning. */
  _thinkingStartedAt?: number
  /** Client-only: the router's choice from the stream's status frame, until the usage record carries it (JCLAW-1222). */
  _route?: MessageRoute
  /** Client-only: prompt tokens of the stream's latest model call, until the usage record carries `lastPrompt`. */
  _contextTokens?: number
}

/** A config entry from /api/config. */
export interface ConfigEntry {
  key: string
  value: string
}

/** The shape returned by GET /api/config. */
export interface ConfigResponse {
  entries: ConfigEntry[]
}

/**
 * One OCR backend in the GET /api/ocr/status response.
 * `available` is the runtime probe (binary on PATH); `enabled` is the user
 * toggle in the Config DB. The Settings page renders the toggle as
 * uninteractive when `available=false`, so a host without the binary
 * installed cannot have the backend turned on by accident.
 */
export interface OcrBackend {
  name: string
  displayName: string
  available: boolean
  enabled: boolean
  version: string | null
  reason: string | null
  configKey: string
  description: string
  installHint: string
}

export interface OcrStatusResponse {
  providers: OcrBackend[]
}

/** One decision model the Ollama server lists; each figure is null where the server states none. */
export interface OllamaDecisionModel {
  name: string
  /** How many tokens one request may hold: the Modelfile's num_ctx, else the model's own. */
  contextTokens: number | null
  /** As Ollama words it, such as `9.5B`; null for a cloud model. */
  parameterSize: string | null
  /** The disk space the model takes; null for a cloud model. */
  sizeBytes: number | null
}

/** GET /api/decision/ollama: the Ollama decision server and its installed decision models (JCLAW-1336). */
export interface OllamaDecisionStatus {
  baseUrl: string
  /** True when `decision.ollama.baseUrl` is stored, rather than inherited from Ollama Local. */
  customized: boolean
  reachable: boolean
  error: string | null
  /** Only models whose capabilities include `decision`: those that run on the server, then its cloud ones. */
  models: OllamaDecisionModel[]
}

/** GET /api/decision/laya: the Laya decision server and what it reports of itself (JCLAW-1447). */
export interface LayaDecisionStatus {
  baseUrl: string
  reachable: boolean
  error: string | null
  /** The checkpoints in the server's memory; empty when it wants a key it was not sent. */
  loaded: string[]
  /** Where they compute, such as `cpu`; null when the server wants a key it was not sent. */
  device: string | null
}

/** A single histogram for a latency segment, as returned by /api/metrics/latency. */
export interface LatencyHistogram {
  count: number
  sum_ms: number
  min_ms: number
  max_ms: number
  p50_ms: number
  p90_ms: number
  p99_ms: number
  p999_ms: number
  buckets?: Array<{ le_ms: number, count: number }>
}

/**
 * Response shape from GET /api/metrics/latency.
 * Nested by channel (web, telegram, task, ...) so each transport's
 * distribution stays separable — see JCLAW-102.
 */
export type LatencyMetrics = Record<string, Record<string, LatencyHistogram>>

/** Response shape from GET /api/metrics/compression: the totals for one window, agent and channel (JF-139). */
export interface CompressionTotals {
  since: string
  /** Every agent and channel in the window, whatever the filter. */
  agents: string[]
  channels: string[]
  compressions: number
  tokensBefore: number
  tokensAfter: number
  inflationGuards: number
  ccrRetrievals: number
  ccrHits: number
  byType: { contentType: string | null, tokensBefore: number, tokensAfter: number }[]
  byAlgorithm: { algorithm: string | null, count: number, tokensBefore: number, tokensAfter: number }[]
  /** Distinct results per tool, and how many a fetch-back returned. */
  byTool: { tool: string, compressed: number, fetched: number }[]
}

/** A skill definition (returned by /api/skills). */
export interface Skill {
  name: string
  description: string | null
  version: string | null
  /** Directory name on disk — typically the same as `name` but may differ for legacy skills. */
  folderName?: string
  author?: string
  isGlobal?: boolean
  location?: string
  /** Tool names this skill depends on (from SKILL.md frontmatter). */
  tools?: string[]
  /** Shell commands this skill contributes to an installing agent's allowlist. */
  commands?: string[]
  /** Optional emoji or symbol from the SKILL.md `icon:` frontmatter; empty string when not declared. */
  icon?: string
  /** A library skill not yet in the vault format: converting it would do more than leave out clutter (JF-410). */
  oldFormat?: boolean
  [key: string]: unknown
}

/**
 * What converting a skill to the vault format did, or would do (JF-410): SkillVaultConverter.Conversion. It names
 * values and paths, never a value.
 */
export interface SkillConversion {
  declared: { name: string, kind: 'secret' | 'setting', origin: string }[]
  valueFiles: SkillValueFile[]
  /** `files` counts a kept folder's files and is 1 for a file; a folder's `from` ends in `/`. */
  moved: { from: string, to: string, files: number, linkUpdated: boolean, note: string | null }[]
  leftOut: { path: string, why: string }[]
  checks: SkillConversionCheck[]
  /** The converted SKILL.md declares a required value, so an agent that adds the skill shows Needs values. */
  declaresValues: boolean
}

export interface SkillValueFile {
  path: string
  outcome: 'removed' | 'removed-already-declared' | 'removed-undeclared' | 'keys-replaced' | 'values-removed'
  names: string[]
  why: string | null
}

export interface SkillConversionCheck {
  kind: 'script' | 'moved' | 'keys-replaced' | 'dropped' | 'warning'
  script: string | null
  reads: string | null
  names: string[]
  movedTo: string | null
  file: string | null
  reason: string | null
  text: string | null
}

/** POST /api/skills/import and /api/skills/catalog/import: ApiSkillsController.SkillImportResponse. */
export interface SkillImportResult {
  status: 'imported' | 'exists' | 'failed'
  skillName: string | null
  message: string | null
  warnings: string[]
  conversion: SkillConversion | null
  version: string | null
  /** The library version it replaced, null for a new skill; for `exists`, the library's version. */
  replacedVersion: string | null
  heldByAgents: boolean
  replacesOldFormat: boolean
}

/** A file in a skill's file tree. */
export interface SkillFile {
  path: string
  size: number
  isText: boolean
  /** SKILL.md and references/*.md only: what the file costs an agent's conversation once read. */
  chars?: number
  estimatedTokens?: number
}

/** Minimal tool reference as returned inside a SkillFilesResponse.tools array. */
export interface SkillToolRef {
  name: string
  /** Optional short description provided by the backend for display. */
  description?: string
  [key: string]: unknown
}

/**
 * Shape returned by GET /api/skills/:name/files (and the matching agent-scoped
 * endpoint). Includes the file tree plus the tool dependencies and commands
 * declared in the skill's SKILL.md frontmatter.
 */
export interface SkillFilesResponse {
  files: SkillFile[]
  tools: SkillToolRef[]
  commands: string[]
  author?: string
}

/**
 * Shape returned by GET /api/skills/:name/files/:path (and the agent-scoped
 * variant) — a single text file's contents for the inline file viewer.
 */
export interface SkillFileContent {
  content: string
}

/**
 * One importable skill, normalized across catalog sources, as returned by
 * GET /api/skills/catalog/search.
 */
export interface CatalogSkill {
  skillId: string
  displayName: string
  /** Provenance: `owner/repo` (GitHub) or `clawhub.ai/slug` (clawhub). */
  source: string
  /** GitHub owner, or clawhub owner handle; may be empty for some sources. */
  owner: string
  repo: string
  /** Canonical web page for the skill (GitHub URL or clawhub page). */
  url: string
  /** Popularity signal used for browse ranking. */
  installs: number
  /** Derived topical category (catalogs have no category field). */
  category: string
  /** Originating catalog id (e.g. `mastra` | `clawhub`) — source badge + import routing. */
  provider: string
}

/** One facet row: a topical category, its icon, and its count in the current
 *  (query-applied, category-unfiltered) result set. The `category` value `All`
 *  is the no-filter pseudo-facet. Static catalogs only. */
export interface CategoryFacet {
  category: string
  icon: string
  count: number
}

/** A configured catalog in the selector. `type` decides the nav model:
 *  `static` = facets + jump-to-page; `dynamic` = live search + cursor Next/Prev. */
export interface CatalogInfo {
  id: string
  displayName: string
  type: 'static' | 'dynamic'
}

/**
 * A page of catalog results (GET /api/skills/catalog/search). `ready=false`
 * means a load/fetch failure. Static catalogs populate `total`/`facets`/
 * `catalogSize`/`scrapedAt` (jump-to-page); dynamic catalogs populate
 * `nextCursor` with `total=-1` and empty `facets` (cursor Next/Prev).
 */
export interface CatalogPage {
  ready: boolean
  results: CatalogSkill[]
  /** Filtered result count (static); `-1` for dynamic (unknown — live). */
  total: number
  page: number
  pageSize: number
  /** Continuation token for the next page (dynamic), else null. */
  nextCursor: string | null
  /** Facet counts; empty for dynamic catalogs. */
  facets: CategoryFacet[]
  /** Loaded snapshot size (static); `-1` for dynamic. */
  catalogSize: number
  /** Snapshot timestamp (static); null for dynamic. */
  scrapedAt: string | null
}

/** A channel configuration status. */
export interface ChannelStatus {
  channelType: string
  enabled: boolean
  config: Record<string, string>
}

/** A log event from /api/logs. */
export interface LogEvent {
  id: number
  level: 'ERROR' | 'WARN' | 'INFO'
  category: string
  message: string
  details: string | null
  timestamp: string
  agentId?: number | null
}

/**
 * A tool binding for a specific agent, as returned by GET /api/agents/:id/tools. An MCP server is one row, its
 * server-level handle; a tool's description and actions come from GET /api/tools/:name.
 */
export interface AgentTool {
  name: string
  /** The tool's one-line summary. */
  shortDescription?: string
  enabled: boolean
  /** The MCP server's name on its handle, which toggles through PUT /api/agents/:id/tool-groups/:group.
   *  Absent or null for native tools. */
  group?: string | null
  [key: string]: unknown
}

/** A skill binding for a specific agent, as returned by GET /api/agents/:id/skills. */
export interface AgentSkill {
  name: string
  description?: string | null
  enabled: boolean
  isGlobal?: boolean
  /** Tool names this skill depends on. */
  tools?: string[]
  /** Shell commands this skill contributes to the effective allowlist. */
  commands?: string[]
  /** Optional emoji or symbol from the SKILL.md `icon:` frontmatter; empty string when not declared. */
  icon?: string
  /** The skill's folder in the agent's workspace, which the API paths name. */
  folderName?: string
  /** Required secrets and settings its SKILL.md declares that the agent cannot be given; not runnable while any is listed. */
  needsValues?: string[]
  /** For each of `needsValues` another skill of the agent holds whose switch is off, that skill. */
  heldBySwitchedOff?: Record<string, string>
  /** For each of `needsValues` another skill of the agent holds that is on but not offered (a tool it needs is off), that skill. */
  heldByNotOffered?: Record<string, string>
  /** For each of `needsValues` another skill holds as a renewed secret with no value yet, that skill, whose sign-in fills it. */
  filledBySignIn?: Record<string, SignInHolder>
  /** Whether the agent is not offered this skill for `needsValues` alone, as each turn it starts is told. */
  withheld?: boolean
  [key: string]: unknown
}

/** GET /api/agents/:id/skills/:name/update-preview (JF-352): what updating the agent's copy from the registry takes. */
export interface SkillUpdatePreview {
  /** Required secrets and settings the new version declares that the agent cannot be given. */
  needs: string[]
  /** For each of `needs` another skill of the agent holds, that skill, which is switched off. */
  heldBySwitchedOff: Record<string, string>
  /** For each of `needs` another skill holds as a renewed secret with no value yet, that skill, whose sign-in fills it. */
  filledBySignIn?: Record<string, SignInHolder>
  /** Files of the agent's copy that JClaw keeps outside the skill before replacing it. */
  keeps: string[]
}

/** A secret or setting an agent's skill holds (JF-356): where a delete moves it, and the agent's other skills that declare it. */
export interface SkillRemovalValue {
  name: string
  /** The skill a delete moves it to; null when no other skill declares it and the delete removes it. */
  movesTo: string | null
  usedBy: string[]
}

/** A switched-on skill that stops when the skill is switched off, and the names it needs from it. */
export interface SkillRemovalStop {
  skill: string
  names: string[]
}

/** GET /api/agents/:id/skills/:name/removal (JF-356): what deleting or switching off the agent's skill does. */
export interface SkillRemovalPreview {
  secrets: SkillRemovalValue[]
  settings: SkillRemovalValue[]
  /** Whether the skill's skill-state/ folder holds anything, such as a session or a cookie jar. */
  savedState: boolean
  /** The files with content in the skill's own credentials/ folder, where skills kept keys before the secrets store. */
  credentialFiles: string[]
  keptFiles: number
  /** Whether the delete asks first; it then needs `plan`, and is refused when anything changed since. */
  asks: boolean
  plan: string
  stopsIfSwitchedOff: SkillRemovalStop[]
}

/**
 * Where a skill that holds a value another skill needs stands (JF-374): `offered` (for a sign-in holder, its sign-in has
 * not run yet), `switchedOff`, `notOffered` (switched on, but a tool it needs is off or it is withheld for a value of
 * its own), or, in a skill's Secrets panel, `notInstalled` (its folder is gone, so no other skill can add the name).
 */
export type HolderState = 'offered' | 'switchedOff' | 'notOffered' | 'notInstalled'

/** The skill whose renewed secret, still empty, holds a name another skill needs, and where that skill stands. */
export interface SignInHolder {
  skill: string
  state: HolderState
}

/**
 * A renewed secret's capture rule (JF-374): the secrets proxy takes the secret's new value from `field`, a JSON field or
 * a response header, of a success or redirect from one of its hosts answering `method` on `path`, to a sign-in that sent
 * `credential`'s stand-in once in `credentialIn`.
 */
export interface SkillSecretCapture {
  method: string
  path: string
  from: 'json' | 'header'
  field: string
  /** One of the skill's secrets, the renewed one itself included, which the sign-in sends. */
  credential: string
  /** Where the sign-in sends it: `json <field>`, `form <field>`, `header <name>`, or `basic` (the Basic auth password). */
  credentialIn: string
}

/** One file kept from a skill's old copy, as GET /api/agents/:id/skills/:name/kept lists it: never its content. */
export interface KeptSkillFile {
  /** Names the file to the delete route and to a secret's or setting's `fromKept`. */
  id: string
  /** Its path in the old copy, such as `credentials/gamma-api-key.txt`. */
  path: string
  size: number
  keptAt: string
}

/** Shape returned by GET /api/agents/:id/workspace/:file. */
export interface WorkspaceFileContent {
  content: string
}

/**
 * One prompt-injection match in a persona file: `[start, end)` in UTF-16 units of the file, its 1-based line,
 * and how to reword it so the rule no longer matches.
 */
export interface PersonaFinding {
  rule: string
  start: number
  end: number
  line: number
  text: string
  hint: string
}

/** One file of GET /api/agents/:id/workspace-scan, in the order the prompt reads them (JF-130). */
export interface PersonaFileScan {
  filename: string
  findings: PersonaFinding[]
}

/**
 * One persona file of GET /api/agents/:id/workspace-approvals (JF-136). The two texts come only while a change waits,
 * for the diff; `diskSha256` is what an approve or reject quotes, and `undoSha256` is set while the newest version is
 * an agent edit that applied on its own.
 */
export interface PersonaApproval {
  filename: string
  pending: boolean
  approvedContent: string | null
  diskContent: string | null
  diskSha256: string
  approvedBy: 'operator' | 'agent' | 'jclaw' | 'upgrade' | null
  approvedAt: string | null
  undoSha256: string | null
}

/** Shape returned by GET /api/agents/:id/workspace-approvals. */
export interface PersonaApprovalsResponse {
  files: PersonaApproval[]
}

/** Shape returned by GET /api/agents/:id/workspace-scan. */
export interface WorkspaceScanResponse {
  files: PersonaFileScan[]
}

/**
 * One node of GET /api/agents/:id/workspace-tree (JCLAW-1247, JF-658). `path` is root-relative
 * with forward slashes. `children` is null for a file and for a folder the request did not open,
 * and an array, possibly empty, for one it did. `size` and `modified` cover a folder's whole
 * subtree. `protected` marks the five Standing Orders files at the root, never delete targets.
 */
export interface WorkspaceEntry {
  path: string
  name: string
  kind: 'file' | 'dir'
  /** A folder's is everything under it, null in a `sizes=false` read, which counts no folder. */
  size: number | null
  /** Epoch ms: a file's last change; a folder's newest change, its own or anything's under it, or null as `size` is. */
  modified: number | null
  protected: boolean
  children: WorkspaceEntry[] | null
}

/**
 * GET /api/agents/:id/workspace-tree, one folder: `total` is the byte sum under that folder, null in a
 * `sizes=false` read of a workspace that holds anything.
 */
export interface WorkspaceListing {
  total: number | null
  entries: WorkspaceEntry[]
}

/**
 * GET /api/agents/:id/workspace-tree?q=: the entries whose names contain `q`, nested under the
 * folders leading to them, with the whole workspace's `total`. `matches` counts every match and
 * `shown` those the tree carries, which the server caps.
 */
export interface WorkspaceMatches extends WorkspaceListing {
  matches: number
  shown: number
}

/** Shape returned by GET /api/agents/:id/shell/effective-allowlist. */
export interface EffectiveAllowlist {
  global: string[]
  bySkill: Record<string, string[]>
}

/** Single entry in the prompt-breakdown arrays. */
export interface PromptBreakdownEntry {
  name: string
  chars: number
  tokens: number
}

/** Shape of GET/POST /api/agents/:id/core-migration. */
export interface CoreMigrationStatus {
  running: boolean
  processed: number
  total: number
  /** This agent's live core count — the number the cap governs. */
  liveCore: number
  /** memory.coreload.maxCount. */
  cap: number
  /** liveCore > cap — what enables the migrate button. Not derivable from `running`. */
  overCap: boolean
  error: string | null
}

/** Shape returned by GET /api/agents/:id/prompt-breakdown. */
export interface PromptBreakdown {
  totalChars: number
  totalTokenEstimate: number
  cacheBoundaryMarker: string
  cacheablePrefixChars: number
  /** Bytes before the core-memory boundary — carries its own breakpoint, so a
   *  core-memory write does not re-prefill it (JCLAW-978). Equals
   *  cacheablePrefixChars when the agent has no core memories. */
  staticPrefixChars: number
  /** Bytes of the core-memory block: cached, but re-prefilled when it changes. */
  coreMemoryChars: number
  variableSuffixChars: number
  /** Where recalled memories go: not in the system prompt, so no section counts them (JF-152). */
  recallPlacement: string
  sections: PromptBreakdownEntry[]
  skills: PromptBreakdownEntry[]
  tools: PromptBreakdownEntry[]
}

/** Shape returned by GET /api/config/:key — a single config entry. */
export interface ConfigValueResponse {
  value: string
}

/** A scheduled/run task row as returned by GET /api/tasks. */
export interface Task {
  id: number
  name: string
  type: string
  status: string
  /**
   * Operational suspend flag, orthogonal to status. When true, a recurring
   * task's scheduled fires are skipped (cadence preserved; resume clears the
   * flag). Drives the Pause/Resume toggle and dims projected calendar fires.
   */
  paused: boolean
  /**
   * When true, a one-shot reminder is auto-deleted once it was delivered.
   * Defaults true for reminders, false for regular tasks; only one-shot
   * reminders are ever auto-deleted (recurring reminders and regular tasks
   * keep their history).
   */
  autoDeleteOnComplete: boolean
  /**
   * JCLAW-260: instruction body. Plain text is a single step; a JSON array
   * of strings is an ordered step list. Parse with {@code parseTaskSteps}.
   */
  description?: string | null
  agentName: string | null
  nextRunAt: string | null
  retryCount: number
  maxRetries: number
  /** Why JClaw paused the task after failed runs; null when it is not paused or was paused by hand. */
  pauseReason?: string | null
  /** Why the last run's output did not arrive; absent when it did, or when no delivery was asked for. */
  undeliveredReason?: string | null
  /**
   * JCLAW-414: id of this task's currently-RUNNING TaskRun, or null when none
   * is in flight. Drives the Actions column's Run-now ↔ Cancel-run icon swap.
   */
  runningRunId: number | null
  /** JCLAW-261: per-task IANA timezone override. Null = fall back to default. */
  timezone?: string | null
  /**
   * JCLAW-261: precomputed effective IANA zone for this task, resolved
   * server-side through (per-task → Config → application.conf → JVM)
   * so the UI doesn't reimplement the fallback chain. Always present.
   */
  effectiveTimezone?: string
  /**
   * JCLAW-1068: tool allow-list for this task's fires. A JSON array, a
   * comma-separated list or a bare name — the shapes TaskTool stored before the
   * field was read. Null means the agent's full toolset.
   */
  enabledToolNames?: string | null
  /**
   * JCLAW-1062: recorded provenance, which decides fire-time trust. 'web' is the
   * operator origin; null classifies as UNKNOWN and fails closed for dangerous
   * tools. Read-only — trust may fall on mutation, never rise (JCLAW-1021).
   */
  originChannel?: string | null
  /**
   * Per-task model pin. Null on both means the fire uses the agent's current
   * model, so an edit to the agent re-points the task with it.
   */
  modelProvider?: string | null
  modelId?: string | null
  [key: string]: unknown
}

/**
 * One TaskRun row as returned by GET /api/tasks/:id/runs (most-recent first).
 * Mirrors ApiTaskRunsController.TaskRunView.
 */
export interface TaskRunView {
  id: number
  status: string | null
  startedAt: string | null
  completedAt: string | null
  durationMs: number | null
  error: string | null
  outputSummary: string | null
  /** Newest turn's text for a still-RUNNING run — a live clip the row shows
   *  before outputSummary exists. Null for terminal runs. */
  latestTurnPreview: string | null
  deliveryStatus: string | null
  deliveryTarget: string | null
  deliveryError: string | null
  traceJson: string | null
  createdAt: string | null
}

/**
 * One subagent run from GET /api/subagent-runs. Mirrors the backend SubagentRunView.
 * A chat started it (parentConversationId) or a task fire did (parentTaskRunId), never both.
 */
export interface SubagentRunView {
  id: number
  parentAgentId: number | null
  parentAgentName: string | null
  childAgentId: number | null
  childAgentName: string | null
  parentConversationId: number | null
  parentTaskRunId: number | null
  parentTaskId: number | null
  parentTaskName: string | null
  childConversationId: number | null
  label: string | null
  mode: string | null
  status: 'RUNNING' | 'COMPLETED' | 'FAILED' | 'KILLED' | 'TIMEOUT'
  startedAt: string | null
  endedAt: string | null
  /** From the list, an excerpt that `outcomeTruncated` marks when cut; GET /api/subagent-runs/{id} returns it whole. */
  outcome: string | null
  outcomeTruncated: boolean
  /** The coding harness's working directory; null for a native subagent run. */
  workdir: string | null
}

/**
 * One task_run_message row as returned by GET /api/task-runs/:id/messages —
 * the turn-by-turn execution trace. Mirrors the backend TaskRunMessageView.
 */
export interface TaskRunMessageView {
  id: number
  turnIndex: number
  role: string | null
  content: string | null
  reasoning: string | null
  toolCalls: string | null
  toolResults: string | null
  truncated: boolean
  createdAt: string | null
}

/**
 * One transcript-search hit from GET /api/task-runs/search — a matched
 * task_run_message plus enough parent context to link back to the run.
 * Mirrors the backend TranscriptSearchHit.
 */
export interface TranscriptSearchHit {
  messageId: number
  role: string | null
  /** Up to 200 characters around the first match, `…` at each cut end; the whole message comes from GET /api/task-runs/{id}/messages. */
  snippet: string
  createdAt: string | null
  taskRunId: number | null
  taskId: number | null
  taskName: string | null
  agentId: number | null
  agentName: string | null
}

/**
 * One TaskRun for the Timeline view from GET /api/task-runs/recent
 * (JCLAW-22 slice TL). Mirrors the backend RecentRunView.
 */
export interface RecentRunView {
  id: number
  taskId: number | null
  taskName: string | null
  status: string | null
  startedAt: string | null
  completedAt: string | null
  durationMs: number | null
}

/**
 * Dashboard KPI aggregate from GET /api/tasks/stats (JCLAW-22 slice K).
 * successRate (0..1) and avgDurationMs are absent when there's nothing to
 * average yet (no terminal / completed runs today).
 */
export interface TaskStats {
  runsToday: number
  successRate?: number | null
  avgDurationMs?: number | null
  pendingCount: number
  runningCount: number
  /**
   * Live schedules suspended by the operator. Task.paused is a flag, not a
   * status, so these rows are still PENDING/ACTIVE server-side — the backend
   * excludes them from pendingCount/activeCount so the two never count one
   * task twice.
   */
  pausedCount: number
  activeCount: number
  failedCount: number
  /**
   * Effective task-retention TTL in days, resolved server-side from
   * tasks.retentionDays (TaskCleanupJob): absent/invalid collapses to the
   * backend default, 0 means cleanup is disabled. The client renders this
   * verbatim and never re-derives the default.
   */
  retentionDays: number
}

/**
 * Provider billing-shape projection from GET /api/providers. Carries the
 * selected paymentModality, monthly subscription price, and the supported-
 * modality set used by the LLM Providers Settings cards.
 */
export interface ProviderInfo {
  name: string
  paymentModality: 'PER_TOKEN' | 'SUBSCRIPTION'
  subscriptionMonthlyUsd: number
  /** `provider.<name>.subscriptionStartedAt`, YYYY-MM-DD; null when unset, and Chat Cost's All then counts from the first turn. */
  subscriptionStartedAt?: string | null
  supportedModalities: ('PER_TOKEN' | 'SUBSCRIPTION')[]
  /** The operator's Remote/Local flag, `provider.<name>.local` (JCLAW-939, JCLAW-1102). */
  local: boolean
  /** `provider.<name>.displayName`, the name the web UI shows it by; null when none is set (JF-1471). */
  displayName?: string | null
}

/** A single persisted model on a provider (stored inside provider.{name}.models JSON). */
export interface ProviderModelDef {
  id: string
  name?: string
  contextWindow?: number
  maxTokens?: number
  supportsThinking?: boolean
  /**
   * Pure reasoning models with no non-thinking mode. UI surfaces a locked-on
   * thinking pill, and the backend sends the model's lowest advertised rung
   * rather than an off signal — on Ollama the off value stops the reasoning
   * being tagged without stopping it happening, and omitting the field
   * inherits the vendor default, which is the priciest rung. The lock governs
   * on/off only; effort levels stay selectable. Implies supportsThinking.
   */
  alwaysThinks?: boolean
  supportsVision?: boolean
  supportsAudio?: boolean
  supportsVideo?: boolean
  promptPrice?: number | null
  completionPrice?: number | null
  cachedReadPrice?: number | null
  cacheWritePrice?: number | null
  thinkingLevels?: string[]
  /** The price fields the operator entered, which the price refresh never replaces (JF-1267). */
  operatorPrices?: string[]
  [key: string]: unknown
}

/** One use a refused model delete names, from the 409's `references` (`ProviderModelReferences.Reference`). */
export interface ProviderModelReference {
  kind: 'agent' | 'task' | 'setting'
  id: string
  name: string | null
  /** The agent or task field naming the model; null for a setting, which `id` names by its config key. */
  field: string | null
}

/**
 * Shape returned by POST /api/providers/:name/discover-models — includes the
 * stored ProviderModelDef fields plus provider-detection hints and an
 * optional ranking from the leaderboard.
 */
export interface DiscoveredModel extends ProviderModelDef {
  isFree?: boolean
  leaderboardRank?: number | null
  thinkingDetectedFromProvider?: boolean
  /**
   * True when alwaysThinks was set from a provider-surfaced field
   * (currently only OpenRouter's architecture.instruct_type for the R1
   * family). False when set from the id-pattern fallback for o-series /
   * QwQ — still saved, with thinking on, because the patterns are tight,
   * unless the provider reported that the model does not think.
   */
  alwaysThinksDetectedFromProvider?: boolean
  visionDetectedFromProvider?: boolean
  audioDetectedFromProvider?: boolean
  videoDetectedFromProvider?: boolean
}

/** Shape returned by POST /api/providers/:name/discover-models. */
export interface DiscoverModelsResponse {
  models: DiscoveredModel[]
}

/** One circuit breaker as `GET /api/breakers` reports it (JCLAW-1170). */
export interface Breaker {
  /** Registry name, `<subsystem>:<target>`: what trip and reset take. */
  name: string
  /** Registry-name prefix: `llm`, `mcp` or `decision`. */
  subsystem: string
  /** What the breaker guards: a provider name, an MCP server name, a decision provider (`jev`). */
  target: string
  state: 'CLOSED' | 'OPEN' | 'HALF_OPEN'
  samples: number
  failures: number
  slowCalls: number
  /** What moved it into `state`; null before it has ever moved. */
  reason: string | null
  /** Whether `reason` was an operator's decision rather than the breaker acting alone. */
  manual: boolean
}

/** A history span `GET /api/router/usage/ollama-cloud` accepts (JCLAW-1449). */
export type CloudUsageRange = '24h' | '7d' | '30d'

/** One model's requests over a span (JF-1238). */
export interface CloudUsageGroup {
  model: string
  requestCount: number
  /** Null for a legacy plan's requests, which carry counts only. */
  usageUsd: number | null
}

export interface CloudUsageBucket {
  from: string
  until: string
  requestCount: number
  /** True for the newest span, still running. */
  partial: boolean
  groups: CloudUsageGroup[]
}

/** Ollama Cloud's request counts over one range, as `GET /api/router/usage/ollama-cloud` reports them. */
export interface CloudUsage {
  provider: string
  range: string
  total: number
  /** Oldest first; empty when `fetchedAt` is null. */
  buckets: CloudUsageBucket[]
  /** The most-used models over the range, ten at most, in ollama.com's order. */
  groups: CloudUsageGroup[]
  /** Requests by the models beyond `groups`. */
  otherModelsRequestCount: number
  /** Null when there is no reading under a minute old: no key, or ollama.com refused or did not answer. */
  fetchedAt: string | null
}

/** A plan's credit, as ollama.com's `/api/balance` reports it; each figure null when the plan does not report it. */
export interface RouterProviderCredit {
  /** Included credit left this period. */
  includedUsd: number | null
  /** Included credit for the whole period. */
  allowanceUsd: number | null
  periodFrom: string | null
  /** End of the included period, exclusive. */
  periodUntil: string | null
  /** Purchased credit left, unexpired only. */
  purchasedUsd: number | null
}

/** One provider's quota, as `GET /api/router/status` reports it. */
export interface RouterProviderUsage {
  provider: string
  prepaid: boolean
  /** Whether JClaw can read this provider's quota; without it only failed calls tell. */
  usageSource: boolean
  /** Whether one of the router's lists names the provider; Settings > Model Router shows only these. */
  listed: boolean
  /** Used fraction of each quota window, 0 to 1, keyed by window name; empty when unknown. */
  windows: Record<string, number>
  /** When each window resets, for the windows whose reset the provider reported. */
  resetsAt: Record<string, string>
  credit: RouterProviderCredit | null
  /** When ollama.com began charging the account in dollars within the credit period, later than its start; null when charged from the start or not known. */
  creditChargedFrom: string | null
  /** Used share of the included credit, 0 to 1, which the budget guard reads beside the windows; null when the plan reports no included credit left, or an allowance missing or 0. */
  creditUsed: number | null
  fetchedAt: string | null
}

export interface RouterStatus {
  available: boolean
  downshiftAt: number
  exhaustedAt: number
  /** The providers the router's lists name, then every other provider with a usage source. */
  providers: RouterProviderUsage[]
  unavailable: Record<string, string>
  /** The zone Settings shows times in. */
  timezone: string
}

/**
 * One configured MCP (Model Context Protocol) server, as surfaced by
 * {@code GET /api/mcp-servers/{id}}. Transport-specific fields are exploded
 * out of the row's stored configJson so the admin form binds directly:
 * {@code command/args/env} for STDIO, {@code url/headers} for HTTP.
 * Status/lastError/lastConnected* are populated from the runtime
 * McpConnectionManager — they're cross-cutting state not stored on the row.
 */
export interface McpServer {
  id: number
  name: string
  enabled: boolean
  /** Offer the server's tools that link a view on every turn, not only a top-level web-chat one. */
  offerViewToolsEverywhere?: boolean
  /** JF-396: the operator lets this STDIO server start without the Main Agent's fence. */
  runUnfenced?: boolean
  /** JF-396: files in JClaw's own folders this STDIO server may read through the fence. */
  fenceReadable?: string[]
  /** JF-718: on macOS the operator lets this STDIO server open apps, files and links through the fence. */
  mayOpenApps?: boolean
  transport: 'STDIO' | 'HTTP'
  /** STDIO only: subprocess executable. Empty for HTTP rows. */
  command: string | null
  /** STDIO only: subprocess args. Empty array for HTTP rows. */
  args: string[]
  /** STDIO only: environment vars. Empty object for HTTP rows. */
  env: Record<string, string>
  /** HTTP only: endpoint URL. null for STDIO rows. */
  url: string | null
  /** HTTP only: request headers. Empty object for STDIO rows. */
  headers: Record<string, string>
  /** Live connection state from McpConnectionManager. */
  status: 'DISCONNECTED' | 'CONNECTING' | 'CONNECTED' | 'ERROR'
  lastError: string | null
  lastConnectedAt: string | null
  lastDisconnectedAt: string | null
  /** Number of MCP tools currently advertised by this server. */
  toolCount: number
  /**
   * Per-tool details for every action this server currently advertises.
   * Sourced from {@code McpConnectionManager.tools(serverName)} at the
   * moment of the response — empty for DISCONNECTED servers. Only the
   * single-server read carries it; the MCP Servers page fetches it when
   * a row's tool list is expanded.
   */
  tools: McpToolInfo[]
  createdAt: string | null
  updatedAt: string | null
  /**
   * Name of the older server this one duplicates — same transport, same config — or
   * null (JCLAW-982). A duplicate spawns a second process and puts every one of its
   * tools into the catalogue twice, which is invisible unless two long endpoint
   * strings are compared by eye.
   */
  duplicateOf: string | null
  /**
   * JCLAW-1443: AUTOMATIC probes with server/discover on every connect and speaks 2026-07-28
   * to a server that answers it; HANDSHAKE never probes and opens with initialize.
   */
  protocol: 'AUTOMATIC' | 'HANDSHAKE'
  /** The protocol version JClaw last connected with, or null before the first connect. */
  protocolVersion: string | null
  /** 1 or 2, shown as MCP v1 or v2: every handshake-era revision is 1, 2026-07-28 on is 2. */
  protocolGeneration: number | null
  /** When JClaw itself moved the server to HANDSHAKE, and why; null once the operator sets it. */
  protocolSwitchedAt: string | null
  protocolSwitchReason: string | null
}

/** One row of {@code GET /api/mcp-servers}: a server without its tools (JF-137). */
export type McpServerSummary = Omit<McpServer, 'tools'>

/** JCLAW-813: a saved prompt in the Prompts Library. The category glyph is a
 *  frontend concern (value → Heroicon), so no icon field travels on the wire. */
export interface Prompt {
  id: number
  title: string
  content: string
  tags: string | null
  category: string
  categoryLabel: string
  createdAt: string | null
  updatedAt: string | null
}

/**
 * JCLAW-1071: one built-in slash command, from GET /api/slash-commands.
 * Derived server-side from the `Commands.Command` enum — the same source
 * Telegram's native dropdown is registered from.
 */
export interface SlashCommand {
  /** The "/x" form the composer inserts. */
  literal: string
  /** Name without the leading slash. */
  name: string
  description: string
}

/** JCLAW-813: one entry in the fixed prompt-category list. */
export interface PromptCategory {
  value: string
  label: string
}

/** One advertised tool on an MCP server. */
export interface McpToolInfo {
  name: string
  description: string
}

/** Result of POST /api/mcp-servers/{id}/test — synchronous connection probe. */
export interface McpTestResult {
  success: boolean
  toolCount: number
  message: string
  toolNames: string[]
  /** The protocol version the test connected with; null when it failed. */
  protocolVersion: string | null
  /** Whether the server offers 2026-07-28, which the test always probes for. */
  offersModern: boolean
}

/**
 * Result of POST /api/providers/{name}/embedding-probe (JCLAW-931).
 *
 * `ok` is false both when the model does not serve embeddings and when the
 * provider served a *different* model than the one asked for — LM Studio ignores
 * the requested model on /v1/embeddings, so a 200 with a valid vector does not on
 * its own mean the selection would be honoured. `error` carries the reason.
 */
export interface EmbeddingProbeResponse {
  provider: string
  model: string
  ok: boolean
  dimensions: number
  error: string | null
}

/**
 * Progress of a memory re-embed (JCLAW-933). `upToDate` is false after a model switch or a failed embedding.
 * `refused` counts the memories the model gives no vector for, which leave it true (JF-1793).
 */
export interface MemoryReembedStatus {
  running: boolean
  processed: number
  total: number
  model: string
  error: string | null
  upToDate: boolean
  refused: number
}

/** A provider model's id paired with its display name. */
export interface ModelRef {
  id: string
  name: string
}

/**
 * GET /api/providers/{name}/embedding-models — the provider's advertised catalog with
 * no capability filtering, for the memory embedding picker. Distinct from
 * discover-models, which drops embedding models so a chat agent cannot be bound to one.
 */
export interface ProviderModelsResponse {
  provider: string
  models: ModelRef[]
  count: number
}

/** JCLAW-1130/1131: the three actionable parts every API error carries under `template`. */
export interface ApiErrorTemplate {
  whatBroke: string
  whatToCheck: string
  /** Null when the failure has no retry path — a breached password is replaceable, not retryable. */
  howToRetry: string | null
}

/** The canonical error body (`utils.ApiResponses.errorBody`). */
export interface ApiErrorBody {
  type: 'error'
  code: string
  message: string
  template: ApiErrorTemplate
}

/**
 * A failed call, normalized for rendering. `code` and `template` are null when the failure
 * produced no envelope — a transport error, a timeout, a proxy's own status page — which is
 * what tells a caller that `message` is raw HTTP status text rather than the server's own.
 */
export interface ApiErrorDetails {
  code: string | null
  message: string
  template: ApiErrorTemplate | null
  /** HTTP status of the refusal, or null when nothing answered. Play's bare notFound() sends no envelope, so a 404 is only readable here. */
  status?: number | null
  /** The form field a 400 is about, when the server names one, so a form can mark that field. */
  field?: string | null
  /** The paths a refusal names for the operator to confirm, when the server lists them (JF-797). */
  paths?: readonly string[]
  /** The scrape that has the address already, on a New scrape form refused for it (JF-1829). */
  scrape?: ScrapeWithAddress
}
