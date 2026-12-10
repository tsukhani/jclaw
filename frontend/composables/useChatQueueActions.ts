import { computed, ref, watch, type ComputedRef, type Ref } from 'vue'
import { useApiMutation } from '~/composables/useApiMutation'
import { useConfirm } from '~/composables/useConfirm'
import type {
  AnsweredRequestView,
  ConversationQueueStatus,
  InterruptedRequestView,
  QueuedMessageView,
  RunningOrigin,
  RunningRequestView,
  SteerForm,
} from '~/composables/useChatQueue'
import type { ApiErrorDetails } from '~/types/api'
import { splitQuotedReply, type QuotedReplyParts } from '~/utils/quoted-reply'
import { includedLine, includedTitle, type RequestKind } from '~/utils/included-answer'

/** A request in the Queue panel's line: one the server listed, so its writes can name it. */
export type QueueLineItem = QueuedMessageView & { id: number }

export type QueueVerb = 'run' | 'pause' | 'resume' | 'cancel' | 'move' | 'clear' | 'steer'
  | 'requeue' | 'dismiss' | 'clear-interrupted' | 'remove-answered' | 'always-interrupt'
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
  /** How many may wait (D6), which a refused Queue again names. */
  limit: Ref<number>
  /** The server's, from the last read (JF-689). */
  interrupted: Ref<InterruptedRequestView[]>
  answered: Ref<AnsweredRequestView[]>
  alwaysInterrupt: Ref<boolean>
  /**
   * Reads the queue again: the server's answer, or null when the read failed. Every other tab reads it on the
   * conversation stream's `queue` cue, which each write sends.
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
  /** Requests whose Run now the server has not answered yet, or whose line it took has not been read back (M1-77, F24). */
  sending: Ref<Set<number>>
  runNow: (item: QueueLineItem) => Promise<void>
  /** Steer it into the running reply as a Redirect or an Ask (JF-205). */
  steer: (item: QueueLineItem, form: SteerForm) => Promise<void>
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
  /** Always interrupt as shown: the operator's choice while its write is in flight, else the server's. */
  alwaysInterrupt: ComputedRef<boolean>
  setAlwaysInterrupt: (on: boolean) => Promise<void>
  /** Remove answered: never asks, since the requests were answered and nothing is lost (D8). */
  removeAnswered: () => Promise<void>
  /** Per interrupted request id: a Queue again or Dismiss the server refused or never answered (M1-69, F23). */
  interruptedNotes: Ref<Record<number, QueueItemNote>>
  /** A failed Clear, or a write on an interrupted request that is no longer listed: said under the subpanel's header. */
  interruptedNote: Ref<QueueItemNote | null>
  /** Interrupted requests whose Queue again or Dismiss the server has not answered yet. */
  interruptedSending: Ref<Set<number>>
  requeue: (entry: InterruptedRequestView) => Promise<void>
  dismiss: (entry: InterruptedRequestView) => Promise<void>
  /** Asks first when two or more are listed, as Clear all does (D8): they are dismissed for good. */
  clearInterrupted: () => Promise<void>
}

/** The first words a control's name and a note's announcement quote (M1-16). */
export function firstWords(text: string, n = 6): string {
  const words = text.trim().split(/\s+/)
  return words.length > n ? `${words.slice(0, n).join(' ')}…` : text.trim()
}

/**
 * A request as the Queue shows it. A Reply sent while a turn runs is stored with the message it quotes folded in ahead
 * of the operator's words (QuotedReply.fold), so only those words tell two replies to one message apart. An included
 * side answer goes by the line naming its side: the transcript's bubble shows the answer.
 */
export function requestWords(text: string, kind: RequestKind = {}): { words: string, quote: QuotedReplyParts | null } {
  const line = includedLine(text, kind)
  if (line) return { words: line, quote: null }
  const quote = splitQuotedReply(text)
  return { words: (quote ? quote.reply : text).trim(), quote }
}

/** What stands for a request in a line of text: its words, else its first file, else what it quotes. */
export function displayWords(request: { text: string | null, attachmentNames: string[] } & RequestKind): string {
  const { words, quote } = requestWords(request.text ?? '', request)
  return words || request.attachmentNames[0] || quote?.label || ''
}

/** The words a request's controls are named by and its outcomes quote. */
export function subjectOf(request: { text: string | null, attachmentNames: string[] } & RequestKind): string {
  return includedSubject(request.text ?? '', request) ?? firstWords(displayWords(request))
}

/**
 * An included request's line cut to its first `n` words, null for any other request. The line quotes its side's title,
 * and a cut left that quote open inside the one around the subject, so the title goes in single quote marks, closed.
 */
export function includedSubject(text: string, kind: RequestKind = {}, n = 6): string | null {
  const title = includedTitle(text, kind)
  return title == null ? null : `From side conversation ‘${firstWords(title, Math.max(1, n - 3))}’`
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

/** M1-27, D17: said under a request whose Steer the reply's last model call left behind. */
export const STEER_MISSED_NOTE = 'Will run as its own turn: the reply made no further model call.'
/** M1-27, F20: a Steer the server refused because the running reply did not start from the operator. */
export const STEER_NOT_YOURS_NOTE = 'Not steered: the running reply didn’t start from you, so it can’t take your message. It runs as its own turn.'

/** What the item says about its Steer while the server reads it as steered into the running reply. */
export function steerNote(item: QueuedMessageView): QueueItemNote | null {
  if (item.steer === 'missed') return { tone: 'info', text: STEER_MISSED_NOTE, verb: 'steer' }
  if (item.steer === 'redirect' || item.steer === 'ask') {
    const form = item.steer === 'ask' ? 'an Ask' : 'a Redirect'
    return { tone: 'info', text: `Steered as ${form}: it joins before the reply’s next model call.`, verb: 'steer' }
  }
  return null
}

/** M1-13, F20: who started a running reply the operator didn't, which is why its Steers are unavailable. */
export function startedByLine(origin: RunningOrigin): string {
  return `Started by ${starter(origin)}, not by you`
}

function starter({ kind, name }: RunningOrigin): string {
  if (kind === 'task') return name ? `the task “${name}”` : 'a task'
  if (kind === 'subagent') return name ? `the subagent “${name}”` : 'a subagent'
  return name ? `the scrape of ${name}` : 'a scrape'
}

/** Why Steer is unavailable on it (D16, F20, F21, F24); undefined when it is offered. */
export function steerDisabledReason(item: QueuedMessageView, sending: boolean): string | undefined {
  if (item.steerRefusal === 'attachments') return 'a message with attachments can’t join a running reply'
  if (item.steerRefusal === 'not_yours') return 'the running reply didn’t start from you'
  if (item.steer === 'missed') return 'its Steer missed the last reply, so it runs as its own turn'
  return sending ? 'it’s being sent now' : undefined
}

/** What a waiting request's bubble says under it (M1-59): its place among those that will run, from `runPlaces`. */
export function queuedStatus(place: number): string {
  if (place === 1) return 'Queued · next'
  const tens = place % 100
  const suffix = tens >= 11 && tens <= 13 ? 'th' : ['th', 'st', 'nd', 'rd'][place % 10] ?? 'th'
  return `Queued · ${place}${suffix}`
}

/** A move said by the row it lands on among every waiting request, as the Move menu counts them (M1-14, M1-25). */
export function movedTo(ids: readonly number[], id: number): string {
  return `Moved to position ${ids.indexOf(id) + 1} of ${ids.length}.`
}

export function moved(ids: readonly number[], id: number, to: number): number[] {
  const next = ids.filter(other => other !== id)
  next.splice(to, 0, id)
  return next
}

export function target(ids: number[], from: number, where: MoveWhere | number) {
  if (typeof where === 'number') return where
  if (where === 'top') return 0
  if (where === 'bottom') return ids.length - 1
  return from + (where === 'up' ? -1 : 1)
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

const GONE = 'it’s no longer waiting: it already ran or was canceled'
const NOT_LISTED = 'it’s no longer listed: it was queued again or dismissed'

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
  // It still waits: the reply the page showed running ended before the Steer reached it.
  if (verb === 'steer' && details?.code === 'steer_no_turn') return { reason: 'the reply it was for has ended', retry: false, gone: false }
  if (status === 404 || status === 409) return { reason: GONE, retry: false, gone: true }
  const message = (details?.message ?? '').replace(/\.$/, '')
  return { reason: message ? message.charAt(0).toLowerCase() + message.slice(1) : 'JClaw refused it', retry: false, gone: false }
}

/**
 * A Queue again or Dismiss the server did not take: F23's reason, whether Retry can help, and whether the request has
 * left the Interrupted list. A Queue again refused at the limit says how to make room (M1-69).
 */
export function interruptedWriteFailure(details: ApiErrorDetails | null, limit: number): { reason: string, retry: boolean, gone: boolean, full: boolean } {
  const status = details?.status ?? null
  if (status == null) return { reason: 'JClaw didn’t answer', retry: true, gone: false, full: false }
  if (status >= 500) return { reason: 'JClaw couldn’t save it', retry: true, gone: false, full: false }
  if (details?.code === 'queue_full') {
    return { reason: `${limit} messages are waiting. Cancel or run one first`, retry: false, gone: false, full: true }
  }
  if (status === 404 || status === 409) return { reason: NOT_LISTED, retry: false, gone: true, full: false }
  const message = (details?.message ?? '').replace(/\.$/, '')
  return { reason: message ? message.charAt(0).toLowerCase() + message.slice(1) : 'JClaw refused it', retry: false, gone: false, full: false }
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
  const interruptedNotes = ref<Record<number, QueueItemNote>>({})
  const interruptedNote = ref<QueueItemNote | null>(null)
  const interruptedSending = ref(new Set<number>())
  /** The Always interrupt the operator just chose, until the read after its write lands. */
  const choosing = ref<boolean | null>(null)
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

  /** Requests whose missed Steer this tab has said, so a reread that still shows it says nothing more (D17). */
  let missedSaid = new Set<number>()
  watch(line, () => {
    if (movesInFlight === 0) order.value = null
    const missed = new Set(listed.value.filter(q => q.steer === 'missed').map(q => q.id))
    for (const q of listed.value) {
      if (q.steer === 'missed' && !missedSaid.has(q.id)) announce(`“${subjectOf(q)}”: ${STEER_MISSED_NOTE}`)
    }
    missedSaid = missed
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
    interruptedNotes.value = {}
    interruptedNote.value = null
    interruptedSending.value = new Set()
    choosing.value = null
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

  /**
   * @returns the server's answer, or null when the write failed or the operator switched conversations meanwhile, and
   * the read of the line it started
   */
  async function itemWrite(item: QueueLineItem, verb: QueueVerb, path: string, method: 'POST' | 'DELETE',
    again: () => void, body?: Record<string, unknown>) {
    const result = await itemSend(item, path, method, body)
    if (result.stale) return { answer: null, read: null }
    const read = reread()
    if (result.ok) return { answer: result.answer, read }
    fail(item, verb, result.details, again)
    return { answer: null, read }
  }

  async function runNow(item: QueueLineItem) {
    if (sending.value.has(item.id)) return
    sending.value = new Set([...sending.value, item.id])
    try {
      // The turn the page shows running: a turn that ended meanwhile is never the one Run now stops (D7).
      const turn = deps.running.value?.turn
      const { answer, read } = await itemWrite(item, 'run', '/run', 'POST', () => void runNow(item), turn != null ? { turn } : {})
      if (!answer) return
      // A turn that ended meanwhile was not stopped, and another may have started: this one runs after it (D7).
      announce(answer.result === 'promoted' ? `“${subjectOf(item)}” runs next` : `Running “${subjectOf(item)}” now`)
      // Sent until the line read back shows where it went: the line it was sent from still offers its actions.
      await read
    }
    finally {
      const next = new Set(sending.value)
      next.delete(item.id)
      sending.value = next
    }
  }

  /** Requests whose Steer is unanswered: a second activation, Enter then a click, sends and announces nothing more. */
  const steering = new Set<number>()
  async function steer(item: QueueLineItem, form: SteerForm) {
    if (sending.value.has(item.id) || steering.has(item.id)) return
    steering.add(item.id)
    try {
      // The turn the page shows running: one that ended meanwhile never takes it.
      const turn = deps.running.value?.turn
      const result = await itemSend(item, '/steer', 'POST', { form, ...(turn != null ? { turn } : {}) })
      if (result.stale) return
      void reread()
      if (result.ok) {
        // A missed Steer is said by the read that shows it, in every tab alike.
        if (result.answer.result !== 'missed') {
          announce(form === 'ask' ? `Asked “${subjectOf(item)}” during the reply` : `Redirected the reply with “${subjectOf(item)}”`)
        }
        return
      }
      if (result.details?.code === 'steer_not_yours') {
        // Nothing is lost: it runs as its own turn, so this is information, not an error (F20).
        notes.value = { ...notes.value, [item.id]: { tone: 'info', text: STEER_NOT_YOURS_NOTE, verb: 'steer' } }
        announce(`“${subjectOf(item)}”: ${STEER_NOT_YOURS_NOTE}`)
        return
      }
      fail(item, 'steer', result.details, () => void steer(item, form))
    }
    finally {
      steering.delete(item.id)
    }
  }

  async function setPaused(item: QueueLineItem, paused: boolean) {
    if ((await itemWrite(item, paused ? 'pause' : 'resume', paused ? '/pause' : '/resume', 'POST',
      () => void setPaused(item, paused))).answer) {
      announce(`${paused ? 'Paused' : 'Resumed'} “${subjectOf(item)}”`)
    }
  }

  async function cancel(item: QueueLineItem) {
    if ((await itemWrite(item, 'cancel', '', 'DELETE', () => void cancel(item))).answer) {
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

  // ── Always interrupt, Answered and Interrupted (JF-689) ──

  const alwaysInterrupt = computed(() => choosing.value ?? deps.alwaysInterrupt.value)

  async function setAlwaysInterrupt(on: boolean) {
    bulkNote.value = null
    choosing.value = on
    const result = await write<{ alwaysInterrupt: boolean }>('/always-interrupt', 'POST', { on })
    if (result.stale) return
    await reread()
    choosing.value = null
    if (result.ok) {
      announce(on
        ? 'Always interrupt is on: each message you send stops the reply and runs at once.'
        : 'Always interrupt is off: each message you send waits its turn.')
      return
    }
    const { reason, retry } = queueWriteFailure(result.details, 'always-interrupt')
    const text = `Couldn’t turn Always interrupt ${on ? 'on' : 'off'}: ${reason}. Nothing changed.`
    bulkNote.value = { tone: 'danger', text, verb: 'always-interrupt', retry: retry ? () => void setAlwaysInterrupt(on) : undefined }
    announce(text)
  }

  async function removeAnswered() {
    if (!deps.answered.value.length) return
    bulkNote.value = null
    const result = await write<{ changed: number }>('/answered', 'DELETE')
    if (result.stale) return
    void reread()
    if (result.ok) {
      const n = result.answer.changed
      announce(`Removed ${n} answered ${n === 1 ? 'request' : 'requests'}.`)
      return
    }
    const { reason, retry } = queueWriteFailure(result.details, 'remove-answered', true)
    const text = `Couldn’t remove them: ${reason}. Nothing changed.`
    bulkNote.value = { tone: 'danger', text, verb: 'remove-answered', retry: retry ? () => void removeAnswered() : undefined }
    announce(text)
  }

  watch(deps.interrupted, (now) => {
    const ids = new Set(now.map(e => e.id))
    if (Object.keys(interruptedNotes.value).every(id => ids.has(Number(id)))) return
    interruptedNotes.value = Object.fromEntries(Object.entries(interruptedNotes.value).filter(([id]) => ids.has(Number(id))))
  })

  function clearInterruptedNote(id: number) {
    if (!(id in interruptedNotes.value)) return
    interruptedNotes.value = Object.fromEntries(Object.entries(interruptedNotes.value).filter(([key]) => Number(key) !== id))
  }

  /** @returns the server's answer, or null when the write failed or the operator switched conversations meanwhile */
  async function interruptedWrite<T>(entry: InterruptedRequestView, verb: 'requeue' | 'dismiss', path: string,
    method: 'POST' | 'DELETE', again: () => void): Promise<T | null> {
    if (interruptedSending.value.has(entry.id)) return null
    clearInterruptedNote(entry.id)
    interruptedNote.value = null
    interruptedSending.value = new Set([...interruptedSending.value, entry.id])
    try {
      const result = await write<T>(`/interrupted/${entry.id}${path}`, method)
      if (result.stale) return null
      void reread()
      if (result.ok) return result.answer
      const { reason, retry, gone, full } = interruptedWriteFailure(result.details, deps.limit.value)
      const phrase = verb === 'requeue' ? 'queue it again' : 'dismiss it'
      const subject = subjectOf(entry)
      const said = verb === 'requeue' ? `Couldn’t queue “${subject}” again` : `Couldn’t dismiss “${subject}”`
      if (gone) {
        interruptedNote.value = { tone: 'danger', text: `${said}: ${reason}. Nothing changed.`, verb }
      }
      else {
        interruptedNotes.value = {
          ...interruptedNotes.value,
          [entry.id]: {
            tone: 'danger',
            text: full ? `Couldn’t ${phrase}: ${reason}.` : `Couldn’t ${phrase}: ${reason}. Nothing changed.`,
            verb,
            retry: retry ? again : undefined,
          },
        }
      }
      announce(`${said}: ${reason}`)
      return null
    }
    finally {
      const next = new Set(interruptedSending.value)
      next.delete(entry.id)
      interruptedSending.value = next
    }
  }

  async function requeue(entry: InterruptedRequestView) {
    const answer = await interruptedWrite<{ result: string }>(entry, 'requeue', '/requeue', 'POST', () => void requeue(entry))
    if (answer) {
      announce(answer.result === 'started'
        ? `Running “${subjectOf(entry)}” now`
        : `Queued “${subjectOf(entry)}” again, at the end of the line`)
    }
  }

  async function dismiss(entry: InterruptedRequestView) {
    if (await interruptedWrite(entry, 'dismiss', '', 'DELETE', () => void dismiss(entry))) {
      announce(`Dismissed “${subjectOf(entry)}”`)
    }
  }

  /** The operator already confirmed, so a Retry sends it again without asking. */
  async function sendClearInterrupted() {
    interruptedNote.value = null
    const result = await write<{ changed: number }>('/interrupted', 'DELETE')
    if (result.stale) return
    void reread()
    if (result.ok) {
      const n = result.answer.changed
      announce(`Dismissed ${n} interrupted ${n === 1 ? 'request' : 'requests'}.`)
      return
    }
    const { reason, retry } = queueWriteFailure(result.details, 'clear-interrupted', true)
    const text = `Couldn’t clear them: ${reason}. Nothing changed.`
    interruptedNote.value = { tone: 'danger', text, verb: 'clear-interrupted', retry: retry ? () => void sendClearInterrupted() : undefined }
    announce(text)
  }

  async function clearInterrupted() {
    const count = deps.interrupted.value.length
    if (count === 0) return
    if (count >= 2) {
      const yes = await useConfirm().confirm({
        title: 'Clear interrupted',
        message: `Dismiss ${count} interrupted requests? They won’t run.`,
        confirmText: 'Clear',
        variant: 'danger',
      })
      if (!yes) return
    }
    await sendClearInterrupted()
  }

  return {
    items,
    notes,
    bulkNote,
    sending,
    runNow,
    steer,
    setPaused,
    setAllPaused,
    cancel,
    clearAll,
    move,
    alwaysInterrupt,
    setAlwaysInterrupt,
    removeAnswered,
    interruptedNotes,
    interruptedNote,
    interruptedSending,
    requeue,
    dismiss,
    clearInterrupted,
  }
}
