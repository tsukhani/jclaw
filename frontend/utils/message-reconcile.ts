import { markAttachmentsDeleted } from '~/utils/attachment-deletions'
import { splitQuotedReply } from '~/utils/quoted-reply'
import { INCLUDED_KIND } from '~/utils/included-answer'
import { hydrateToolCalls } from '~/utils/tool-calls'
import { initCollapsedState } from '~/utils/thinking'
import type { Message, MessageAttachment, ToolCall } from '~/types/api'

/**
 * Server-id reconciliation for optimistic chat rows (JCLAW-690 stage 4e; pure
 * logic extracted verbatim from pages/chat.vue). Kept as pure functions here so
 * the subtle role-stack pairing — the part most likely to regress — is
 * unit-testable without mounting the page or faking a stream. Every merge of
 * fetched rows into the chat goes through {@link mergeNewRows}, which calls
 * {@link backfillServerIds}.
 *
 * Pair id-less local rows with their server-side counterparts by role,
 * mutating local rows to carry the server id, so subsequent id-membership
 * checks dedupe correctly. A sent message pairs only with a saved row holding
 * its words: by role alone it took the row of a message queued behind it and
 * saved before it paired, and showed its own words there (JF-939). A reply
 * bubble pairs only within its own turn, after its message's saved row and
 * before the next message's: by role alone it took the reply of a message
 * queued behind it and answered before it paired (JF-940).
 *
 * Algorithm: build a per-role LIFO stack of unpaired server ids. Sent messages
 * pair first, back to front, each with the latest saved row holding its words.
 * A reply bubble whose init frame named the message its turn saved takes that
 * turn's reply, wherever it sits (JF-942). The other reply bubbles below a saved
 * message then pair front to back, each with its turn's reply ({@link
 * replyIndex}); any other row pops the latest server id of its role. Server rows whose ids are already present locally are excluded
 * from the stacks up front so they can't be re-stolen.
 *
 * Earlier versions walked both lists backwards in lockstep and broke on the
 * first role mismatch — that fell over when the server list contained
 * intermediate {@code tool} / {@code system} rows the local list never
 * tracked (e.g., a JCLAW-270 async subagent that injects a system-role
 * announce between the parent's user turn and the parent's final assistant
 * reply). The role-stack walk skips those intermediates without false
 * pairings: a local row whose role's stack runs dry stays id-less.
 *
 * {@link reconcileWindow} below is the merge every incremental fetch of
 * hydrated rows goes through: the chat page's live merge ({@link mergeNewRows})
 * and a Background row's subagent transcript (useSubagentTranscript) alike.
 */

/** Set of message ids already present on local rows. */
export function collectLocalTakenIds(local: Message[]): Set<number> {
  const ids = new Set<number>()
  for (const L of local) {
    if (typeof L.id === 'number') ids.add(L.id)
  }
  return ids
}

/**
 * Build a per-role LIFO stack of unpaired server ids, skipping any id
 * already present locally so it can't be re-stolen.
 */
export function groupUnpairedServerIdsByRole(fresh: Message[], localTakenIds: Set<number>): Map<string, number[]> {
  const idsByRole = new Map<string, number[]>()
  for (const R of fresh) {
    if (typeof R.id !== 'number' || !R.role) continue
    if (localTakenIds.has(R.id)) continue
    const list = idsByRole.get(R.role) ?? []
    list.push(R.id)
    idsByRole.set(R.role, list)
  }
  return idsByRole
}

/** Index server rows by id for fast post-pairing flag-copy lookups. */
export function indexFreshById(fresh: readonly Message[]): Map<number, Message> {
  const freshById = new Map<number, Message>()
  for (const R of fresh) {
    if (typeof R.id === 'number') freshById.set(R.id, R)
  }
  return freshById
}

/** `held`: saved copies kept for sends not yet answered, which pair with nothing here but still start their turns. */
export function backfillServerIds(local: Message[], fresh: Message[], held: ReadonlySet<number> = new Set()): boolean {
  const localTakenIds = collectLocalTakenIds(local)
  const idsByRole = groupUnpairedServerIdsByRole(fresh.filter(r => !held.has(r.id!)), localTakenIds)
  // Index server rows by id so the post-pairing pass below can also copy
  // server-side flags (currently just JCLAW-291 truncated) onto the local
  // optimistic rows. Without this the in-flight assistant bubble would
  // never gain its truncation marker until a hard reload.
  const freshById = indexFreshById(fresh)
  let mutated = false
  const pair = (L: Message, list: number[], at: number) => {
    L.id = list.splice(at, 1)[0]!
    const R = freshById.get(L.id)
    if (R?.truncated) L.truncated = true
    // A reply's stored text carries its quoted block (JCLAW-1299); render that rather than the client copy.
    if (L._quote && R) {
      L.content = R.content
      delete L._quote
    }
    if (L._stopped && R) takeSavedRow(L, R)
    mutated = true
  }
  const users = idsByRole.get('user') ?? []
  for (const L of local.toReversed()) {
    if (L.id || L.role !== 'user') continue
    const at = users.findLastIndex(id => holdsWordsOf(freshById.get(id)!, L))
    if (at >= 0) pair(L, users, at)
  }
  // Oldest first, after the messages pair: a bubble below a saved message takes the first turn from it on whose reply
  // no shown row holds, so a later turn's bubble passes the earlier turns' replies by, and none takes a later reply.
  const turns = turnsOf([...local, ...fresh])
  const replies = idsByRole.get('assistant') ?? []
  pairKnownTurns(local, replies, turns, pair)
  for (const L of pairBelowSaved(local, replies, turns, pair).toReversed()) {
    const list = idsByRole.get(L.role!)
    if (list?.length) pair(L, list, list.length - 1)
  }
  return mutated
}

type Pair = (L: Message, list: number[], at: number) => void

/** A bubble that knows its turn's saved message takes that turn's reply or none, wherever later rows have sorted it. */
function pairKnownTurns(local: Message[], replies: number[], turns: Turns, pair: Pair) {
  for (const L of local) {
    if (L.id || typeof L._answers !== 'number') continue
    const own = ownReply(L._answers, turns)
    const at = own === undefined ? -1 : replies.indexOf(own)
    if (at >= 0) pair(L, replies, at)
  }
}

/** Pairs each reply bubble below a saved message; returns the bubbles left, which pair by role from the newest. */
function pairBelowSaved(local: Message[], replies: number[], turns: Turns, pair: Pair): Message[] {
  const unanchored: Message[] = []
  let start: number | undefined
  for (const L of local) {
    if (L.role === 'user') start = L.id
    if (L.id || !L.role || L.role === 'user' || typeof L._answers === 'number') continue
    if (L.role !== 'assistant' || typeof start !== 'number') unanchored.push(L)
    else {
      const at = replyIndex(replies, start, turns)
      if (at >= 0) pair(L, replies, at)
    }
  }
  return unanchored
}

interface Turns {
  /** Ids of the saved messages that start a turn, ascending. */
  starts: number[]
  /** Ids of the saved assistant rows, ascending. */
  replies: number[]
  /** The assistant rows that end a turn: no tool calls, and no tool result after them. */
  finals: Set<number>
}

/**
 * Only a message with no kind, or a side's answer the operator included, which waits in line as any request does
 * (JF-692), starts a turn where it is saved: a steered request is saved inside the turn it joined (JF-205), and a notice
 * can be saved while another turn runs. A notice that wakes a turn of its own is saved while the turn before it still
 * runs, so the woken turn's rows follow that turn's reply, not the notice (JF-1472): a turn's reply is the first row
 * after its start that ends a turn, and the rows after it, up to the next start, are turns the notices woke.
 */
function turnsOf(rows: Message[]): Turns {
  // The later copy of a row wins: the fetched one, not the shown one hydrating hung the turn's earlier calls on.
  const byId = new Map<number, Message>()
  for (const r of rows) if (typeof r.id === 'number') byId.set(r.id, r)
  const ids = [...byId.keys()].sort((a, b) => a - b)
  const finals = new Set(ids.filter((id, i) => {
    const r = byId.get(id)!
    const next = ids[i + 1]
    return r.role === 'assistant' && !r.toolCalls?.length && (next === undefined || byId.get(next)!.role !== 'tool')
  }))
  return {
    starts: ids.filter((id) => {
      const r = byId.get(id)!
      return r.role === 'user' && (!r.messageKind || r.messageKind === INCLUDED_KIND)
    }),
    replies: ids.filter(id => byId.get(id)!.role === 'assistant'),
    finals,
  }
}

/**
 * The index in `free` of the reply of the first turn from saved row `start` on whose reply is in `free`. A turn whose
 * reply a shown row holds, or that failed and saved none, belongs to another bubble; the last turn ends the search.
 */
function replyIndex(free: number[], start: number, turns: Turns): number {
  for (let from = start; ;) {
    const at = repliesFrom(from, turns).map(id => free.indexOf(id)).find(i => i >= 0) ?? -1
    const next = turns.starts.find(s => s > from)
    if (at >= 0 || next === undefined) return at
    from = next
  }
}

/** The reply of the turn whose rows follow saved row `start`: the first to end a turn, else its latest round. */
function ownReply(start: number, turns: Turns): number | undefined {
  return repliesFrom(start, turns)[0]
}

/**
 * The replies of the turns between saved row `start` and the next start, in order: each row that ends a turn, then the
 * latest round of a turn still running.
 */
function repliesFrom(start: number, { starts, replies, finals }: Turns): number[] {
  const next = starts.find(s => s > start) ?? Infinity
  const ended: number[] = []
  let running: number | undefined
  for (const id of replies) {
    if (id <= start || id >= next) continue
    if (finals.has(id)) {
      ended.push(id)
      running = undefined
    }
    else running = id
  }
  return running === undefined ? ended : [...ended, running]
}

/**
 * Settles the bubbles that know their turn's saved message once the rest have paired (JF-942). The open bubble's
 * reply, saved before a stream slower than the turn brought its frames, is held back, so the bubble is its one copy
 * until it takes the reply's id at the turn's end; a round still carrying tool calls shows, as any does mid-turn. A
 * bubble whose reply a shown row already holds gives way to that row: an ended one, and an open one once that reply
 * is final, as when a merge showed it before the turn's late frames opened the bubble.
 */
function settleKnownTurns(shown: Message[], fresh: Message[], pairable: (m: Message) => boolean) {
  const streaming = new Set<number>()
  const superseded = new Set<Message>()
  const turns = turnsOf([...shown, ...fresh])
  const shownIds = new Set(shown.map(m => m.id))
  const freshById = indexFreshById(fresh)
  for (const bubble of shown) {
    if (typeof bubble.id === 'number' || bubble._local || typeof bubble._answers !== 'number') continue
    const reply = ownReply(bubble._answers, turns)
    if (reply === undefined) continue
    const open = !pairable(bubble)
    // The fetched copy, not the shown one: hydrating hangs a turn's earlier calls on its final reply too.
    const final = !freshById.get(reply)?.toolCalls?.length
    if (shownIds.has(reply)) {
      if (!open || (final && freshById.has(reply))) superseded.add(bubble)
    }
    else if (open && final) streaming.add(reply)
  }
  return { streaming, superseded }
}

/** Whether `saved` holds the words `sent` was typed with; a reply's stored text carries its quoted block first (JCLAW-1299). */
function holdsWordsOf(saved: Message, sent: Message): boolean {
  if (!sent._quote) return (saved.content ?? '') === (sent.content ?? '')
  return splitQuotedReply(saved.content)?.reply === (sent.content ?? '')
}

/**
 * A stopped bubble shows what streamed, with a note the client wrote; once paired it shows the row the stop left, its
 * marker or a reply saved before the stop landed, as a reload shows it (JF-217).
 */
function takeSavedRow(L: Message, R: Message): void {
  L.content = R.content
  L.messageKind = R.messageKind
  L.reasoning = R.reasoning
  L.usage = R.usage
  // The live duration outranks usage's, which a marker never carries: a reload's card reads only the saved row.
  delete L._thinkingDurationMs
  delete L._thinkingStartedAt
  delete L._route
  delete L._stopped
}

/** What {@link reconcileWindow} made of a window of fetched rows. */
export interface ReconciledWindow {
  /** The window's rows in server order, each the shown copy where one exists. */
  rows: Message[]
  /** The window's rows not shown before, with the collapse defaults applied. */
  additions: Message[]
  /** Whether a shown row changed. */
  changed: boolean
}

/** A shown call as it stood before the merge, and the row whose block held it. */
interface PriorCall {
  expanded: boolean | undefined
  /** The operator set `expanded` away from the default for the call's place, which only the last call has open. */
  chosen: boolean
  owner: Message
  ownerOpen: boolean
}

function sameToolCalls(a: ToolCall[], b: ToolCall[]): boolean {
  return a.length === b.length && a.every((tc, i) => tc.id === b[i]!.id && tc.resultText === b[i]!.resultText
    && (tc.roundText ?? null) === (b[i]!.roundText ?? null))
}

/**
 * The tool-calls block a row shows on load: collapsed, which keeps the transcript dense, with only its last call
 * open, so opening the block shows that call's result at once.
 */
export function applyToolCallDefaults(m: Message): void {
  const calls = m.toolCalls ?? []
  if (!calls.length) return
  m.toolCallsCollapsed = true
  calls.forEach((tc, i) => {
    tc._expanded = i === calls.length - 1
  })
}

// A call the operator opened or closed keeps that state on whichever row now holds it, the rest take the defaults,
// and a row that takes calls from a block the operator left open opens; a row that already showed calls keeps its block.
function settleCallStates(row: Message, had: ToolCall[], prior: Map<string, PriorCall>): void {
  const calls = row.toolCalls ?? []
  const takesOpen = calls.some((tc) => {
    const p = prior.get(tc.id)
    return p != null && p.owner !== row && p.ownerOpen
  })
  const collapsed = row.toolCallsCollapsed
  applyToolCallDefaults(row)
  if (takesOpen) row.toolCallsCollapsed = false
  else if (had.length) row.toolCallsCollapsed = collapsed
  for (const tc of calls) {
    const p = prior.get(tc.id)
    if (p?.chosen) tc._expanded = p.expanded
  }
}

// Every field the server sends, so one it sets on an attachment already shown, as `deleted`, reaches the row; a
// client-only field starts with `_`.
function attachmentDigest(att: MessageAttachment): string {
  return JSON.stringify(Object.entries(att).filter(([k, v]) => !k.startsWith('_') && v != null)
    .sort(([a], [b]) => a.localeCompare(b)))
}

function sameAttachments(a: MessageAttachment[], b: MessageAttachment[]): boolean {
  return a.length === b.length && a.every((att, i) => attachmentDigest(att) === attachmentDigest(b[i]!))
}

// Hydration hangs a turn's calls on its last row so far, so between two fetches a row already shown can gain a call's
// result or hand its calls on to a later row; left stale, they render twice.
function syncHydratedFields(shown: Message, fresh: Message, prior: Map<string, PriorCall>): boolean {
  let changed = false
  const prevCalls = shown.toolCalls ?? []
  const nextCalls = fresh.toolCalls ?? []
  if (!sameToolCalls(prevCalls, nextCalls)) {
    shown.toolCalls = nextCalls
    settleCallStates(shown, prevCalls, prior)
    changed = true
  }
  const prevAttachments = shown.attachments ?? []
  const nextAttachments = fresh.attachments ?? []
  if (!sameAttachments(prevAttachments, nextAttachments)) {
    shown.attachments = nextAttachments
    changed = true
  }
  return changed
}

/**
 * Merges `fresh`, the server's rows from some point of a conversation on, into the rows `shown` holds, matched by
 * server id. Hydrates `fresh`, then brings each shown row in the window to what a reload would show on it, its tool
 * calls, results and attachments, in place, keeping its other client-only state; rows not shown come back as
 * additions with the collapse defaults applied. Rows with no server id are left alone. `fresh` must begin where
 * nothing earlier waits to attach, the conversation's start or a row after a settled one, as `newRowsCursor` picks:
 * a window that began within a run of tool rounds would hang their calls and attachments elsewhere than a reload does.
 */
export function reconcileWindow(shown: readonly Message[], fresh: Message[]): ReconciledWindow {
  hydrateToolCalls(fresh as unknown as Array<Record<string, unknown>>)
  // Nothing takes `deleted` back, so a read begun before a delete it lands after must not show the attachment again, on
  // whichever row hydration now hangs it.
  markAttachmentsDeleted(fresh, new Set(shown.flatMap(m => m.attachments ?? []).filter(a => a.deleted).map(a => a.uuid)))
  const shownById = indexFreshById(shown)
  const window: Array<{ fresh: Message, shown: Message | undefined }> = []
  const seen = new Set<number>()
  for (const m of fresh) {
    if (typeof m.id !== 'number' || seen.has(m.id)) continue
    seen.add(m.id)
    window.push({ fresh: m, shown: shownById.get(m.id) })
  }
  // Read before any row changes, so a call that moves to another row keeps its state.
  const prior = new Map<string, PriorCall>()
  for (const { shown: owner } of window) {
    if (!owner) continue
    const calls = owner.toolCalls ?? []
    calls.forEach((tc, i) => {
      const chosen = tc._expanded != null && tc._expanded !== (i === calls.length - 1)
      prior.set(tc.id, { expanded: tc._expanded, chosen, owner, ownerOpen: owner.toolCallsCollapsed === false })
    })
  }
  const rows: Message[] = []
  const additions: Message[] = []
  let changed = false
  for (const { fresh: m, shown: s } of window) {
    if (!s) {
      additions.push(m)
      if (m.toolCalls?.length) settleCallStates(m, [], prior)
    }
    else if (syncHydratedFields(s, m, prior)) changed = true
    rows.push(s ?? m)
  }
  // Additions only: re-collapsing every row would fold a thinking card the reader just opened.
  initCollapsedState(additions)
  return { rows, additions, changed }
}

/** What {@link mergeNewRows} made of the rows a fetch returned. */
export interface MergedRows {
  /** The shown list after the merge. */
  rows: Message[]
  /** The fetched rows not shown before, with the collapse defaults applied. */
  additions: Message[]
  /** Whether a shown row changed, a row was added, or the order moved. */
  changed: boolean
  /** Whether a fetched row was held back for a send not yet answered, which a merge after the answer shows. */
  held: boolean
}

/**
 * Merges `fresh`, the server's rows after some message, into the shown list as a reload would show them. A `_sending`
 * row pairs with nothing until its send is answered, since the send may be queued rather than saved; for each, newest
 * first, the newest fetched user row no shown row has and with its typed words (a quoted reply's words after its
 * quote) is held back as its saved copy, so the message never shows twice, and the merge after the answer pairs them.
 * A copy is held back only while there are more of them than shown rows with those words waiting on their save, which
 * were sent first and so take the older ones. The other id-less rows that `pairable` allows then take the ids of their
 * saved copies among the rest
 * ({@link backfillServerIds}). The rows with a server id go in id order, the order the messages endpoint's cursor
 * reads return, so a row that commits below a shown one lands where a reload puts it, each the shown copy where one
 * exists. A `_local` row, which nothing pairs with, stays after the saved row it followed; the other rows still
 * without an id, which wait on their save or stream, come last, in their order, but for a bubble whose reply a shown
 * row holds, and the reply of the open bubble's turn stays out until the bubble takes it ({@link settleKnownTurns}).
 * A row the window does not hold keeps its place.
 */
export function mergeNewRows(shown: Message[], fresh: Message[], pairable: (m: Message) => boolean = () => true): MergedRows {
  const unpaired = shown.filter(m => typeof m.id !== 'number')
  const taken = new Set(shown.map(m => m.id).filter((id): id is number => typeof id === 'number'))
  const waiting = unpaired.filter(m => m.role === 'user' && !m._local && !m._sending && pairable(m))
  const held = new Set<number>()
  for (const s of shown.filter(m => m._sending && !m._local).reverse()) {
    const copies = fresh.filter(r => typeof r.id === 'number' && r.role === 'user' && !taken.has(r.id) && !held.has(r.id)
      && holdsWordsOf(r, s))
    const claimed = waiting.filter(w => w.content === s.content && Boolean(w._quote) === Boolean(s._quote)).length
    if (copies.length > claimed) held.add(copies.at(-1)!.id!)
  }
  backfillServerIds(shown.filter(m => typeof m.id === 'number' || (!m._local && !m._sending && pairable(m))), fresh, held)
  const backfilled = unpaired.some(m => typeof m.id === 'number')
  const { streaming, superseded } = settleKnownTurns(shown, fresh, pairable)
  // A held copy is no other row's to pair with.
  const kept = held.size || streaming.size ? fresh.filter(r => !held.has(r.id!) && !streaming.has(r.id!)) : fresh
  const window = reconcileWindow(shown, kept)
  const byId = new Map<number, Message>()
  const localAfter = new Map<number | null, Message[]>()
  const unsaved: Message[] = []
  let before: number | null = null
  for (const m of shown) {
    if (typeof m.id === 'number') {
      byId.set(m.id, m)
      before = m.id
    }
    else if (m._local) localAfter.set(before, [...localAfter.get(before) ?? [], m])
    else if (!superseded.has(m)) unsaved.push(m)
  }
  for (const m of window.rows) byId.set(m.id!, m)
  const rows = [...localAfter.get(null) ?? []]
  for (const m of [...byId.values()].sort((a, b) => a.id! - b.id!)) rows.push(m, ...localAfter.get(m.id!) ?? [])
  rows.push(...unsaved)
  const moved = rows.length !== shown.length || rows.some((m, i) => m !== shown[i])
  return { rows, additions: window.additions, changed: backfilled || window.changed || moved, held: held.size > 0 }
}

/**
 * The render digest a chat row's renderer takes as `renderToken` (JCLAW-690). Rows live in a shallowRef and are
 * mutated in place, so a change to a field below carries no reference change on the row and would not re-render it:
 * a collapse toggle, a call's open state, and what {@link reconcileWindow} brings to a row already shown, its calls,
 * their results and its attachments. Not a `:key`; the row identity stays `msg.id ?? msg._key`.
 */
export function messageRenderToken(msg: Message): string {
  const calls = (msg.toolCalls ?? [])
    .map(tc => `${tc.id}:${tc._expanded ? 1 : 0}:${tc.resultText == null ? '-' : tc.resultText.length}`)
    .join(',')
  const attachments = (msg.attachments ?? []).map(attachmentDigest).join(',')
  return `${!!msg.thinkingCollapsed}|${!!msg.toolCallsCollapsed}|${calls}|${attachments}|${msg._route?.model ?? ''}${msg._route?.failover ? '!' : ''}`
}
