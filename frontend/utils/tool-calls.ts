import type { ToolCall, ToolCallResultStructured } from '~/types/api'
import { isSteered } from '~/utils/steered-message'

/**
 * JCLAW-170: merge tool-role message rows into the following assistant
 * response's {@code toolCalls} list.
 *
 * Backend persistence shape (emitted by
 * {@code /api/conversations/:id/messages}):
 *
 *  1. assistant row with {@code content: null, toolCalls: [persisted-tool-call-objects]}, and on a
 *     round's first call {@code roundText}, what the model wrote in that round
 *  2. tool row per call with {@code content: "result text", toolResults:
 *     "<tool_call_id>", toolResultStructured: {...} | undefined}
 *  3. assistant row with the final response {@code content}, or the stop marker of a turn stopped first, which
 *     renders the calls above its text or its bare note.
 *
 * The tool-role rows are filtered out of the transcript by {@code
 * shouldDisplayMessage}; the intermediate assistant-with-toolCalls row has
 * no content so it's also filtered. Before those filters kick in we walk
 * the full list, build one normalized {@link ToolCall} per invocation
 * (arguments + icon from the persisted assistant row, result text and
 * structured payload from the matching tool row), and hang the resulting
 * array on the {@code toolCalls} field of the next assistant row that does
 * render.
 *
 * Mutates its input for simplicity — the caller is expected to have just
 * loaded the list and has no other references to it.
 */

interface PersistedToolCall {
  id: string
  type?: string
  function: { name: string, arguments: string }
  icon?: string
}

interface RawRow {
  role?: string
  content?: string | null
  reasoning?: string | null
  toolCalls?: PersistedToolCall[] | ToolCall[] | null
  toolResults?: string | null
  toolResultStructured?: ToolCallResultStructured | null
  roundText?: string | null
  /** JCLAW-228: generate_image persists its produced image on the
   *  intermediate (content-null) assistant row alongside the tool call.
   *  That row gets filtered, so its attachments are carried onto the
   *  rendering row the same way its toolCalls are. */
  attachments?: unknown[] | null
  [k: string]: unknown
}

function looksPersisted(tc: PersistedToolCall | ToolCall): tc is PersistedToolCall {
  return typeof (tc as PersistedToolCall).function === 'object'
    && (tc as PersistedToolCall).function !== null
    && typeof (tc as PersistedToolCall).function.name === 'string'
}

type ResultsByCallId = Map<string, { text: string, structured: ToolCallResultStructured | null }>

function indexToolResults(msgs: RawRow[]): ResultsByCallId {
  // Index tool-role rows by tool_call_id so the assistant pass can splice
  // result text/structured payloads onto each ToolCall without re-walking.
  const resultsByCallId: ResultsByCallId = new Map()
  for (const m of msgs) {
    if (m.role === 'tool' && typeof m.toolResults === 'string') {
      resultsByCallId.set(m.toolResults, {
        text: m.content ?? '',
        structured: m.toolResultStructured ?? null,
      })
    }
  }
  return resultsByCallId
}

function normalizeToolCall(
  raw: PersistedToolCall | ToolCall,
  resultsByCallId: ResultsByCallId,
): ToolCall | null {
  if (!looksPersisted(raw)) {
    // Already normalized — pass through. Lets callers feed hydrate()
    // output back in idempotently, and keeps live-SSE test fixtures
    // working without a parallel hydration path.
    return raw
  }
  if (!raw.id || !raw.function?.name) return null
  const r = resultsByCallId.get(raw.id)
  return {
    id: raw.id,
    name: raw.function.name,
    icon: raw.icon ?? 'wrench',
    arguments: raw.function.arguments ?? '',
    resultText: r?.text ?? null,
    resultStructured: r?.structured ?? null,
  }
}

function collectNormalizedCalls(
  rawCalls: Array<PersistedToolCall | ToolCall>,
  resultsByCallId: ResultsByCallId,
): ToolCall[] {
  const out: ToolCall[] = []
  for (const raw of rawCalls) {
    if (!raw || typeof raw !== 'object') continue
    const normalized = normalizeToolCall(raw, resultsByCallId)
    if (normalized) out.push(normalized)
  }
  return out
}

function attachLeftoverPending(
  msgs: RawRow[],
  pending: ToolCall[],
  pendingAttachments: unknown[],
): void {
  // Edge case: a mid-turn reload where the final assistant-with-content row
  // hasn't landed yet. Attach the leftover calls (and any carried-over
  // attachments) to the last assistant row we saw so they render instead of
  // getting dropped silently.
  for (let i = msgs.length - 1; i >= 0; i--) {
    const row = msgs[i]
    if (row?.role === 'assistant') {
      if (pending.length) row.toolCalls = pending
      if (pendingAttachments.length) {
        row.attachments = [
          ...(Array.isArray(row.attachments) ? row.attachments : []),
          ...pendingAttachments,
        ]
      }
      break
    }
  }
}

/** Calls + attachments accumulated off filtered intermediate rows, awaiting the next content row. */
interface Pending {
  calls: ToolCall[]
  attachments: unknown[]
}

function pendingIsEmpty(p: Pending): boolean {
  return p.calls.length === 0 && p.attachments.length === 0
}

/**
 * Drain an intermediate (content-null) tool-call row into the pending accumulator: its normalized
 * calls, and — JCLAW-228 — any attachments generate_image persisted on it (that row is filtered out
 * of the transcript, so the attachment must ride forward to the row that renders). The raw shapes are
 * nulled off the row so the renderer doesn't re-render them.
 */
function drainIntermediateRow(m: RawRow, resultsByCallId: ResultsByCallId, pending: Pending): void {
  if (!Array.isArray(m.toolCalls)) return
  const calls = collectNormalizedCalls(m.toolCalls, resultsByCallId)
  // The row is filtered out of the transcript, so its round's text rides forward on the call it came before.
  if (m.roundText && calls[0]) calls[0].roundText = m.roundText
  pending.calls.push(...calls)
  m.toolCalls = null
  if (Array.isArray(m.attachments) && m.attachments.length) {
    pending.attachments.push(...m.attachments)
    m.attachments = null
  }
}

/** Flush the accumulated calls/attachments onto the first assistant row that has actual content. */
function flushIntoContentRow(m: RawRow, pending: Pending): void {
  if (!m.content || pendingIsEmpty(pending)) return
  if (pending.calls.length) {
    m.toolCalls = pending.calls
    pending.calls = []
  }
  if (pending.attachments.length) {
    m.attachments = [
      ...(Array.isArray(m.attachments) ? m.attachments : []),
      ...pending.attachments,
    ]
    pending.attachments = []
  }
}

/** The fields the window rules read from a loaded Message, which RawRow's index signature would refuse. */
interface LoadedRow {
  id?: number
  role: string
  content: string | null
  toolCalls?: unknown[] | null
  attachments?: unknown[] | null
  subagentRunId?: number | null
  messageKind?: string | null
}

// True once a row leaves nothing for hydrateToolCalls to carry forward, false while calls wait for a content row.
function settlesAt(m: RawRow | LoadedRow, settled: boolean): boolean {
  if (m.role !== 'assistant') return settled
  if (m.content) return true
  const drains = Array.isArray(m.toolCalls)
    && (m.toolCalls.length > 0 || (Array.isArray(m.attachments) && m.attachments.length > 0))
  return drains ? false : settled
}

/**
 * Index of the first user row a window of `rows` can open at: hydrating from it gives the same rows as hydrating
 * from the start, since nothing earlier is still waiting to attach. 0 when `rows` open the conversation, -1 when
 * no row qualifies. A row inside a subagent run never opens one, so a run is never split.
 */
export function turnWindowStart(rows: ReadonlyArray<RawRow | LoadedRow>, opensConversation: boolean): number {
  if (opensConversation) return 0
  let settled = false
  for (let i = 0; i < rows.length; i++) {
    const m = rows[i]!
    // A steered request is part of the turn it joined, so it never opens a window either.
    if (settled && m.role === 'user' && !m.subagentRunId && !isSteered(m)) return i
    settled = settlesAt(m, settled)
  }
  return -1
}

/** Id of the newest row after which nothing waits to attach, so rows fetched after it hydrate on their own. */
export function settledRowId(rows: ReadonlyArray<RawRow | LoadedRow>): number | null {
  for (let i = rows.length - 1; i >= 0; i--) {
    const m = rows[i]!
    if (typeof m.id === 'number' && m.role === 'assistant' && m.content) return m.id
  }
  return null
}

export function hydrateToolCalls(msgs: RawRow[]): void {
  const resultsByCallId = indexToolResults(msgs)
  const pending: Pending = { calls: [], attachments: [] }
  for (const [i, m] of msgs.entries()) {
    // A request steered into the turn joined after these calls ran: they show above it, not on the reply below (JF-205).
    if (m.role === 'user' && isSteered(m) && !pendingIsEmpty(pending)) {
      attachLeftoverPending(msgs.slice(0, i), pending.calls, pending.attachments)
      pending.calls = []
      pending.attachments = []
      continue
    }
    if (m.role !== 'assistant') continue
    drainIntermediateRow(m, resultsByCallId, pending)
    flushIntoContentRow(m, pending)
  }
  if (!pendingIsEmpty(pending)) {
    attachLeftoverPending(msgs, pending.calls, pending.attachments)
  }
}

// The arguments that best say what a call did, most telling first; a call with none of them previews its first argument.
const PREVIEW_ARGUMENTS = ['label', 'query', 'command', 'path', 'url', 'task']

/** One argument of a call, cut to 80 characters: the most telling one, else the first, named; null with none. */
export function toolCallArgument(tc: Pick<ToolCall, 'arguments'>): string | null {
  if (!tc.arguments) return null
  try {
    const parsed = JSON.parse(tc.arguments) as Record<string, unknown>
    const telling = PREVIEW_ARGUMENTS.find((key) => {
      const value = parsed[key]
      return typeof value === 'string' && value.trim() !== ''
    })
    if (telling) return String(parsed[telling]).slice(0, 80)
    const first = Object.keys(parsed)[0]
    if (first === undefined) return null
    const v = parsed[first]
    const preview = typeof v === 'string' ? v : JSON.stringify(v)
    return `${first}: ${String(preview).slice(0, 80)}`
  }
  catch {
    return tc.arguments.slice(0, 80)
  }
}

/**
 * JCLAW-170: compact one-line label for a tool call. web_search reads as
 * "Searched <q>" to match the reference UX; every other call names its tool,
 * then previews one argument, truncated.
 */
export function toolCallPreview(tc: Pick<ToolCall, 'name' | 'arguments'>): string {
  if (tc.name === 'web_search' && tc.arguments) {
    try {
      const parsed = JSON.parse(tc.arguments) as Record<string, unknown>
      if (typeof parsed.query === 'string') return `Searched "${parsed.query}"`
    }
    catch {
      // Not JSON: previewed below like any other call's arguments.
    }
  }
  const argument = toolCallArgument(tc)
  return argument === null ? tc.name : `${tc.name} · ${argument}`
}
