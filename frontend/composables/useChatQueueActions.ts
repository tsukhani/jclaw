import { computed, ref, watch, type ComputedRef, type Ref } from 'vue'
import { useApiMutation } from '~/composables/useApiMutation'
import { useConfirm } from '~/composables/useConfirm'
import type { ConversationQueueStatus, QueuedMessageView, RunningRequestView } from '~/composables/useChatBackgroundTurn'
import type { ApiErrorDetails } from '~/types/api'
import { splitQuotedReply, type QuotedReplyParts } from '~/utils/quoted-reply'

/** A request in the Queue panel's line: one the server listed, so its writes can name it. */
export type QueueLineItem = QueuedMessageView & { id: number }

export type QueueVerb = 'run' | 'pause' | 'resume' | 'cancel' | 'move' | 'clear'
export type MoveWhere = 'top' | 'up' | 'down' | 'bottom'

/** M1-27: a write whose outcome is not what was asked, said under the item it concerns or, for a header action, the header. */
export interface QueueItemNote {
  tone: 'danger' | 'info'
  text: string
  /** The write that failed: focus goes back to its control once a Retry that worked takes the note away. */
  verb: QueueVerb
  /** Only where a second try can succeed: the server never answered, or failed to save. */
  retry?: () => void
  /** Set when the write was refused because the request had left the line: the header shows it once the reread drops the item. */
  left?: string
}

export interface UseChatQueueActionsDeps {
  conversationId: Ref<number | null>
  /** The server's line, from the last read. */
  line: Ref<QueuedMessageView[]>
  running: Ref<RunningRequestView | null>
  /**
   * Reads the queue again: the server's answer, or null when the read failed. Every other tab reads it on the
   * `conversation.busy` event each write publishes.
   */
  reread: () => Promise<ConversationQueueStatus | null>
  /** Says it through the page's polite live region (D53), which stays mounted while the rail folds or closes. */
  announce: (text: string) => void
}

export interface UseChatQueueActions {
  /** The line as shown: the server's, with a move this tab made shown before the server's next read lists it. */
  items: ComputedRef<QueueLineItem[]>
  /** Per request id. */
  notes: Ref<Record<number, QueueItemNote>>
  /** A failed Pause all, Resume all or Clear all, or a write on a request that has left the line; the next write clears it. */
  bulkNote: Ref<QueueItemNote | null>
  /** Requests whose Run now the server has not answered yet (M1-77, F24). */
  sending: Ref<Set<number>>
  runNow: (item: QueueLineItem) => Promise<void>
  setPaused: (item: QueueLineItem, paused: boolean) => Promise<void>
  setAllPaused: (paused: boolean) => Promise<void>
  cancel: (item: QueueLineItem) => Promise<void>
  /** Asks first when two or more wait (D8). */
  clearAll: () => Promise<void>
  /**
   * To a named place or a 0-based index in the line. Moves run one after another, each against the line the one before
   * it left. A move the line overtook is sent once more against the line read back, ahead of the request it was put
   * ahead of (M1-27).
   */
  move: (item: QueueLineItem, where: MoveWhere | number) => Promise<void>
}

/** The first words a control's name and a note's announcement quote (M1-16). */
function firstWords(text: string, n = 6): string {
  const words = text.trim().split(/\s+/)
  return words.length > n ? `${words.slice(0, n).join(' ')}…` : text.trim()
}

/**
 * A request as the Queue shows it. A Reply sent while a turn runs is stored with the message it quotes folded in ahead
 * of the operator's words (QuotedReply.fold), so only those words tell two replies to one message apart.
 */
export function requestWords(text: string): { words: string, quote: QuotedReplyParts | null } {
  const quote = splitQuotedReply(text)
  return { words: (quote ? quote.reply : text).trim(), quote }
}

/** What stands for a request in a line of text: its words, else its first file, else what it quotes. */
export function displayWords(request: { text: string | null, attachmentNames: string[] }): string {
  const { words, quote } = requestWords(request.text ?? '')
  return words || request.attachmentNames[0] || quote?.label || ''
}

/** The words a request's controls are named by and its outcomes quote. */
export function subjectOf(request: { text: string | null, attachmentNames: string[] }): string {
  return firstWords(displayWords(request))
}

/**
 * Each request's place among those that will run, 0 for a paused one. A subagent result waiting to wake the agent is
 * left out of the list but keeps its place in line and runs in it, so it counts: the server's positions skip it, and a
 * move made here before the server's next read puts the k-th request shown in the k-th place the listed ones hold.
 */
export function runPlaces(line: readonly { position: number, paused?: boolean }[]): number[] {
  const places = line.map(q => q.position).sort((a, b) => a - b)
  let pausedAhead = 0
  return line.map((q, k) => {
    if (q.paused) {
      pausedAhead++
      return 0
    }
    return places[k]! - pausedAhead
  })
}

/** A move said by the row it lands on among every waiting request, as the Move menu counts them (M1-14, M1-25). */
function movedTo(ids: readonly number[], id: number): string {
  return `Moved to position ${ids.indexOf(id) + 1} of ${ids.length}.`
}

function moved(ids: readonly number[], id: number, to: number): number[] {
  const next = ids.filter(other => other !== id)
  next.splice(to, 0, id)
  return next
}

/**
 * Where a move the line overtook goes in the line read back: ahead of the first request it was put ahead of that still
 * waits, else last. Most often the drain took the first request meanwhile, so a place counted from the top would land
 * one too far down.
 */
function placeIn(fresh: readonly number[], asked: readonly number[], id: number): number {
  const rest = fresh.filter(other => other !== id)
  const ahead = asked.slice(asked.indexOf(id) + 1).find(other => rest.includes(other))
  return ahead == null ? rest.length : rest.indexOf(ahead)
}

const GONE = 'it’s no longer waiting: it ran, or another tab canceled it'

/**
 * F23's reason for a failed write, whether Retry can help, and whether the request has left the line. `them` for a
 * header action's, which concerns every waiting request.
 */
export function queueWriteFailure(details: ApiErrorDetails | null, verb: QueueVerb, them = false): { reason: string, retry: boolean, gone: boolean } {
  const status = details?.status ?? null
  if (status == null) return { reason: 'JClaw didn’t answer', retry: true, gone: false }
  if (status >= 500) return { reason: `JClaw couldn’t save ${them ? 'them' : 'it'}`, retry: true, gone: false }
  // Only a resend's refusal reaches here: the first one is sent again against the line read back.
  if (verb === 'move' && details?.code === 'queue_line_changed') return { reason: 'the line kept changing', retry: false, gone: false }
  if (status === 404 || status === 409) return { reason: GONE, retry: false, gone: true }
  const message = (details?.message ?? '').replace(/\.$/, '')
  return { reason: message ? message.charAt(0).toLowerCase() + message.slice(1) : 'JClaw refused it', retry: false, gone: false }
}

/**
 * The Queue panel's writes on the open web conversation's line (JF-228). Each goes through `useApiMutation`, rereads the
 * queue on success, and on failure leaves F23's line under its item and announces it. The chat page holds it rather than
 * the section, which unmounts whenever the rail closes: a write answered meanwhile must still be said, its note and its
 * "Sending…" still shown once the rail opens again (M1-27, M1-77).
 */
export function useChatQueueActions(deps: UseChatQueueActionsDeps): UseChatQueueActions {
  const { conversationId, line, reread, announce } = deps
  const notes = ref<Record<number, QueueItemNote>>({})
  const bulkNote = ref<QueueItemNote | null>(null)
  const sending = ref(new Set<number>())
  /** This tab's moves, applied over the server's order until a read with no move in flight replaces it. */
  const order = ref<number[] | null>(null)
  let movesInFlight = 0
  let moveChain: Promise<void> = Promise.resolve()

  const listed = computed(() => line.value.filter((q): q is QueueLineItem => typeof q.id === 'number'))
  const items = computed<QueueLineItem[]>(() => {
    const server = listed.value
    const mine = order.value
    if (!mine) return server
    const byId = new Map(server.map(q => [q.id, q]))
    const kept = mine.flatMap(id => byId.get(id) ?? [])
    // A request that arrived since the move goes where the server put it: behind the line this tab ordered.
    const arrived = server.filter(q => !mine.includes(q.id))
    return [...kept, ...arrived]
  })

  watch(line, () => {
    if (movesInFlight === 0) order.value = null
    // A note on a request that left the line has nothing left to sit under.
    const ids = new Set(listed.value.map(q => q.id))
    const gone = Object.entries(notes.value).filter(([id]) => !ids.has(Number(id))).map(([, note]) => note)
    if (!gone.length) return
    notes.value = Object.fromEntries(Object.entries(notes.value).filter(([id]) => ids.has(Number(id))))
    const said = gone.findLast(note => note.left)
    if (said?.left) bulkNote.value = { tone: 'danger', text: said.left, verb: said.verb }
  })
  watch(conversationId, () => {
    notes.value = {}
    bulkNote.value = null
    sending.value = new Set()
    order.value = null
  })

  function clearNote(id: number) {
    if (!(id in notes.value)) return
    notes.value = Object.fromEntries(Object.entries(notes.value).filter(([key]) => Number(key) !== id))
  }

  function fail(item: QueueLineItem, verb: QueueVerb, details: ApiErrorDetails | null, again: () => void) {
    const { reason, retry, gone } = queueWriteFailure(details, verb)
    const subject = `Couldn’t ${verb} “${subjectOf(item)}”`
    notes.value = {
      ...notes.value,
      [item.id]: {
        tone: 'danger',
        text: `Couldn’t ${verb} it: ${reason}. Nothing changed.`,
        verb,
        retry: retry ? again : undefined,
        left: gone ? `${subject}: ${reason}. Nothing changed.` : undefined,
      },
    }
    announce(`${subject}: ${reason}`)
  }

  /** A write on a request the line no longer lists: said under the header, as a note that lost its item is. */
  function failGone(item: QueueLineItem, verb: QueueVerb) {
    const subject = `Couldn’t ${verb} “${subjectOf(item)}”: ${GONE}`
    bulkNote.value = { tone: 'danger', text: `${subject}. Nothing changed.`, verb }
    announce(subject)
  }

  /** One write against the conversation the panel showed when it was pressed. */
  async function write<T>(path: string, method: 'POST' | 'DELETE', body?: Record<string, unknown>) {
    const convoId = conversationId.value
    if (convoId == null) return { ok: false as const, details: null, stale: true }
    const api = useApiMutation()
    const answer = await api.mutate<T>(`/api/conversations/${convoId}/queue${path}`, { method, ...(body ? { body } : {}) })
    const stale = conversationId.value !== convoId
    if (answer == null) return { ok: false as const, details: api.errorDetails.value, stale }
    return { ok: true as const, answer, stale }
  }

  /** One write on one request, whose failure is the caller's to say. */
  async function itemSend(item: QueueLineItem, path: string, method: 'POST' | 'DELETE', body?: Record<string, unknown>) {
    clearNote(item.id)
    bulkNote.value = null
    return write<{ result?: string }>(`/${item.id}${path}`, method, body)
  }

  /** @returns the server's answer, or null when the write failed or the operator switched conversations meanwhile */
  async function itemWrite(item: QueueLineItem, verb: QueueVerb, path: string, method: 'POST' | 'DELETE',
    again: () => void, body?: Record<string, unknown>) {
    const result = await itemSend(item, path, method, body)
    if (result.stale) return null
    void reread()
    if (result.ok) return result.answer
    fail(item, verb, result.details, again)
    return null
  }

  async function runNow(item: QueueLineItem) {
    if (sending.value.has(item.id)) return
    sending.value = new Set([...sending.value, item.id])
    try {
      // The turn the page shows running: a turn that ended meanwhile is never the one Run now stops (D7).
      const turn = deps.running.value?.turn
      const answer = await itemWrite(item, 'run', '/run', 'POST', () => void runNow(item), turn != null ? { turn } : {})
      // A turn that ended meanwhile was not stopped, and another may have started: this one runs after it (D7).
      if (answer) announce(answer.result === 'promoted' ? `“${subjectOf(item)}” runs next` : `Running “${subjectOf(item)}” now`)
    }
    finally {
      const next = new Set(sending.value)
      next.delete(item.id)
      sending.value = next
    }
  }

  async function setPaused(item: QueueLineItem, paused: boolean) {
    if (await itemWrite(item, paused ? 'pause' : 'resume', paused ? '/pause' : '/resume', 'POST',
      () => void setPaused(item, paused))) {
      announce(`${paused ? 'Paused' : 'Resumed'} “${subjectOf(item)}”`)
    }
  }

  async function cancel(item: QueueLineItem) {
    if (await itemWrite(item, 'cancel', '', 'DELETE', () => void cancel(item))) {
      announce(`Canceled “${subjectOf(item)}”`)
    }
  }

  /** A header action's write. Its failure stays in view under the header, which folding the section never hides. */
  async function bulkWrite(verb: 'pause' | 'resume' | 'clear', path: string, method: 'POST' | 'DELETE',
    again: () => void, done: (changed: number) => string) {
    bulkNote.value = null
    const result = await write<{ changed: number }>(path, method)
    if (result.stale) return
    void reread()
    if (result.ok) {
      announce(done(result.answer.changed))
      return
    }
    const { reason, retry } = queueWriteFailure(result.details, verb, true)
    const text = `Couldn’t ${verb} them: ${reason}. Nothing changed.`
    bulkNote.value = { tone: 'danger', text, verb, retry: retry ? again : undefined }
    announce(text)
  }

  async function setAllPaused(paused: boolean) {
    await bulkWrite(paused ? 'pause' : 'resume', paused ? '/pause' : '/resume', 'POST', () => void setAllPaused(paused),
      () => (paused ? 'Paused every waiting message.' : 'Resumed every paused message.'))
  }

  /** The operator already confirmed, so a Retry sends it again without asking. */
  async function sendClear() {
    await bulkWrite('clear', '', 'DELETE', () => void sendClear(),
      changed => `Cleared ${changed} waiting ${changed === 1 ? 'message' : 'messages'}.`)
  }

  async function clearAll() {
    const count = items.value.length
    if (count === 0) return
    if (count >= 2) {
      const yes = await useConfirm().confirm({
        title: 'Clear all waiting',
        message: `Clear ${count} waiting messages? They won’t run.`,
        confirmText: 'Clear all',
        variant: 'danger',
      })
      if (!yes) return
    }
    await sendClear()
  }

  function target(ids: number[], from: number, where: MoveWhere | number) {
    if (typeof where === 'number') return where
    if (where === 'top') return 0
    if (where === 'bottom') return ids.length - 1
    return from + (where === 'up' ? -1 : 1)
  }

  /**
   * Sends one move, and once more against the line read back if the line overtook it; never a third time. A Retry
   * gets the order the move asked for, so it aims as the resend does rather than at a place counted from the top.
   */
  async function sendMove(item: QueueLineItem, seen: number[], to: number,
    retry: (asked: readonly number[]) => void) {
    const convoId = conversationId.value
    let landed = moved(seen, item.id, to)
    const again = () => retry(landed)
    order.value = landed
    let result = await itemSend(item, '/move', 'POST', { to, order: seen })
    if (!result.ok && !result.stale && result.details?.code === 'queue_line_changed') {
      const status = await reread()
      if (conversationId.value !== convoId) return
      if (status == null) {
        order.value = null
        fail(item, 'move', null, again)
        return
      }
      const fresh = (status.pending ?? []).flatMap(q => (typeof q.id === 'number' ? [q.id] : []))
      if (!fresh.includes(item.id)) {
        order.value = null
        failGone(item, 'move')
        return
      }
      const place = placeIn(fresh, landed, item.id)
      if (place === fresh.indexOf(item.id)) {
        // The line read back already holds it where it was asked to go.
        order.value = null
        announce(movedTo(fresh, item.id))
        return
      }
      landed = moved(fresh, item.id, place)
      order.value = landed
      result = await itemSend(item, '/move', 'POST', { to: place, order: fresh })
    }
    if (result.stale) return
    void reread()
    // Said only once the server took it: a refusal said a tick after a success can go unheard.
    if (result.ok) {
      announce(movedTo(landed, item.id))
      return
    }
    order.value = null
    fail(item, 'move', result.details, again)
  }

  function move(item: QueueLineItem, where: MoveWhere | number) {
    return queueMove(item, (seen, from) => target(seen, from, where), false)
  }

  function queueMove(item: QueueLineItem, aim: (seen: number[], from: number) => number, retried: boolean) {
    const run = async () => {
      const seen = items.value.map(q => q.id)
      const from = seen.indexOf(item.id)
      const to = aim(seen, from)
      if (from < 0 || to < 0 || to >= seen.length) return
      if (to === from) {
        // A Retry whose line already holds it there: the note goes, or its Retry would do nothing.
        if (retried) {
          clearNote(item.id)
          announce(movedTo(seen, item.id))
        }
        return
      }
      movesInFlight++
      try {
        await sendMove(item, seen, to,
          asked => void queueMove(item, now => placeIn(now, asked, item.id), true))
      }
      finally {
        movesInFlight--
      }
    }
    const queued = moveChain.then(run)
    moveChain = queued.catch(() => {})
    return queued
  }

  return { items, notes, bulkNote, sending, runNow, setPaused, setAllPaused, cancel, clearAll, move }
}
