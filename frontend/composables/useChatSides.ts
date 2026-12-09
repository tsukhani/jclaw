import { getCurrentScope, onScopeDispose, ref, watch, type Ref } from 'vue'
import { useApiMutation } from '~/composables/useApiMutation'
import { firstWords, moved, movedTo, target, type MoveWhere } from '~/composables/useChatQueueActions'
import { useEventBus } from '~/composables/useEventBus'
import { useLatestRequest } from '~/composables/useLatestRequest'
import type { ApiErrorDetails } from '~/types/api'

/** One side conversation as `GET /api/conversations/{id}/sides` lists it (JF-233, JF-692, D25). */
export interface SideConversation {
  id: number
  title: string
  state: 'running' | 'answered' | 'included' | 'failed'
  /** When it started running, was answered, was included, or failed, ISO-8601. */
  at: string
  /** Why it failed; null in the other states. */
  reason: string | null
}

/** The side a `/side` started, as `POST /api/chat/turn` answers it. */
export interface StartedSide {
  id: number
  title: string
  running: boolean
}

/** M1-27: an Include or a move the server did not take, said under the side it concerns. */
export interface SideNote {
  text: string
  /** Only where a second try can succeed: the server never answered, or failed to save. */
  retry?: () => void
}

const SIDE_GONE = 'it was deleted'

/** F23's reason an Include failed, whether Retry can help, and whether the side has left the list. */
export function includeFailure(details: Readonly<ApiErrorDetails> | null): { reason: string, retry: boolean, gone: boolean, full: boolean } {
  const status = details?.status ?? null
  if (status == null) return { reason: 'JClaw didn’t answer', retry: true, gone: false, full: false }
  if (status >= 500) return { reason: 'JClaw couldn’t save it', retry: true, gone: false, full: false }
  // M1-69's wording: the line holds as many as it may, and only the operator can make room.
  if (details?.code === 'queue_full') {
    return { reason: `${(details.message ?? '').replace(/\.$/, '')}. Cancel or run one first`, retry: false, gone: false, full: true }
  }
  if (details?.code === 'side_already_included') return { reason: 'its latest answer is already included', retry: false, gone: false, full: false }
  // The list showed it answered; another tab gave it a new prompt, or that prompt failed, before the Include arrived.
  if (details?.code === 'side_not_answered') return { reason: 'it has no answer to include now', retry: false, gone: false, full: false }
  if (status === 404) return { reason: SIDE_GONE, retry: false, gone: true, full: false }
  const message = (details?.message ?? '').replace(/\.$/, '')
  return { reason: message ? message.charAt(0).toLowerCase() + message.slice(1) : 'JClaw refused it', retry: false, gone: false, full: false }
}

/** F23's reason a move of a side failed, whether Retry can help, and whether the side has left the list. */
export function sideMoveFailure(details: Readonly<ApiErrorDetails> | null): { reason: string, retry: boolean, gone: boolean } {
  const status = details?.status ?? null
  if (status == null) return { reason: 'JClaw didn’t answer', retry: true, gone: false }
  if (status >= 500) return { reason: 'JClaw couldn’t save it', retry: true, gone: false }
  if (status === 404) return { reason: SIDE_GONE, retry: false, gone: true }
  const message = (details?.message ?? '').replace(/\.$/, '')
  return { reason: message ? message.charAt(0).toLowerCase() + message.slice(1) : 'JClaw refused it', retry: false, gone: false }
}

function failureOf(error: Readonly<ApiErrorDetails> | null): string {
  if (error?.status == null) return 'JClaw didn\'t answer, so no side conversation started.'
  return `No side conversation started: ${error.message}`
}

interface SideTurnAnswer {
  status: string
  content?: string
  side?: StartedSide
}

// The server reads a command as its name, any `@bot` suffix, then its arguments.
const SIDE_COMMAND = /^\/side(?:@\S*)?\s+(\S[\s\S]*)$/i

/** The prompt a message starts a side conversation with, or null when it is no `/side`, or names no prompt. */
export function sidePromptOf(text: string): string | null {
  return SIDE_COMMAND.exec(text.trim())?.[1]?.trim() ?? null
}

export interface UseChatSidesDeps {
  selectedConvoId: Ref<number | null>
  selectedAgentId: Ref<number | null>
  /** Whether the open conversation is one of Chat's own, the only kind a side starts from. */
  startsSides: Ref<boolean>
}

/**
 * The open conversation's side conversations (JF-233) for the Queue's Side subpanel. The server holds them, so every
 * tab shows the same list: it is read when the conversation opens, on each `conversation.sides` event for it, on each
 * `conversation.busy` event for a side it lists, whose state that changes, and when the bus reconnects.
 *
 * Include queues an answered side's latest answer in the open conversation's line (JF-692, D22), and a move sets only
 * the list's order, in every tab (D19); either one the server did not take is said under its side (M1-27).
 *
 * A `/side` this tab sends is taken out of the transcript, as nothing a side does is written into its parent: the
 * started side is announced and revealed in the list, and a side that could not start says why under the Side heading.
 */
export function useChatSides({ selectedConvoId, selectedAgentId, startsSides }: UseChatSidesDeps) {
  const sides = ref<SideConversation[]>([])
  /** The open conversation once a read of its sides has answered; null until one has. */
  const loadedFor = ref<number | null>(null)
  /** The side this tab just started, which the list expands to and brings into view. */
  const revealId = ref<number | null>(null)
  /** Bumped when a side this tab did not start appears, so a collapsed Queue shows its unseen dot. */
  const arrivals = ref(0)
  /** Why the last `/side` this tab sent started nothing; null when it did, or none was sent. */
  const note = ref<string | null>(null)
  /**
   * Bumped once each `/side` this tab sent has its answer, whatever it was, so the page can bring the Side subpanel
   * into view: the composer keeps nothing of the command, and the subpanel is where its outcome shows.
   */
  const outcomes = ref(0)
  const announcement = ref<string | null>(null)
  const reads = useLatestRequest()
  const known = new Set<number>()
  const starting = ref(0)
  /** M1-27's line under each side whose last Include or move was not taken. */
  const notes = ref<Record<number, SideNote>>({})
  /** The sides an Include was sent for and not yet answered: a second press sends nothing. */
  const including = ref<ReadonlySet<number>>(new Set())
  // Each move waits for the one before, so it is sent against the order that one left.
  let moveChain: Promise<void> = Promise.resolve()

  let announceTimer: ReturnType<typeof setTimeout> | undefined
  if (getCurrentScope()) onScopeDispose(() => clearTimeout(announceTimer))
  function announce(text: string) {
    // Emptied first, then filled, so the same words said twice are said again; handed back to the page after a while.
    announcement.value = ''
    clearTimeout(announceTimer)
    announceTimer = setTimeout(() => {
      announcement.value = text
      announceTimer = setTimeout(() => {
        announcement.value = null
      }, 4000)
    }, 100)
  }

  async function load() {
    const token = reads.begin()
    const id = selectedConvoId.value
    if (id == null) return
    let read: SideConversation[]
    try {
      read = await $fetch<SideConversation[]>(`/api/conversations/${id}/sides`)
    }
    catch {
      // The list shown stays: an unread list is not an empty one.
      return
    }
    if (!reads.isCurrent(token) || selectedConvoId.value !== id) return
    const listed = Array.isArray(read) ? read : []
    // A first read only learns what is there; a side another tab starts arrives in a later one. One this tab is still
    // starting is its own, whose answer reveals it.
    const first = loadedFor.value !== id
    const fresh = listed.filter(s => !known.has(s.id))
    fresh.forEach(s => known.add(s.id))
    if (!first && fresh.length && starting.value === 0) arrivals.value++
    sides.value = listed
    loadedFor.value = id
    const ids = new Set(listed.map(s => s.id))
    if (Object.keys(notes.value).some(key => !ids.has(Number(key)))) {
      notes.value = Object.fromEntries(Object.entries(notes.value).filter(([key]) => ids.has(Number(key))))
    }
  }

  async function start(text: string) {
    const conversationId = selectedConvoId.value
    const agentId = selectedAgentId.value
    if (conversationId == null || agentId == null) return
    note.value = null
    starting.value++
    const post = useApiMutation()
    let answer: SideTurnAnswer | null
    try {
      answer = await post.mutate<SideTurnAnswer>('/api/chat/turn', {
        method: 'POST',
        body: { agentId, conversationId, message: text },
      })
    }
    finally {
      starting.value--
    }
    if (selectedConvoId.value !== conversationId) return
    const side = answer?.side
    if (side) {
      known.add(side.id)
      revealId.value = side.id
      // Saved but not started, it lists as failed with the reason, so no note under the heading says it twice; the
      // server's answer, which says where to send its prompt again, is announced.
      announce(side.running ? `Side conversation started: ${side.title}` : (answer?.content ?? `Side conversation not started: ${side.title}`))
      await load()
      outcomes.value++
      return
    }
    note.value = answer?.content ?? failureOf(post.errorDetails.value)
    announce(note.value)
    outcomes.value++
  }

  function setNote(id: number, value: SideNote | null) {
    const rest = Object.fromEntries(Object.entries(notes.value).filter(([key]) => Number(key) !== id))
    notes.value = value ? { ...rest, [id]: value } : rest
  }

  /** Include (M1-29): queues the side's latest answer at the end of the open conversation's line, or runs it now. */
  async function include(side: SideConversation): Promise<void> {
    const conversationId = selectedConvoId.value
    if (conversationId == null || side.state !== 'answered' || including.value.has(side.id)) return
    setNote(side.id, null)
    note.value = null
    including.value = new Set([...including.value, side.id])
    const post = useApiMutation()
    let answer: { result: string } | null
    try {
      answer = await post.mutate<{ result: string }>(`/api/conversations/${conversationId}/sides/${side.id}/include`, { method: 'POST' })
    }
    finally {
      const next = new Set(including.value)
      next.delete(side.id)
      including.value = next
    }
    if (selectedConvoId.value !== conversationId) return
    void load()
    const subject = firstWords(side.title)
    if (answer) {
      announce(answer.result === 'started'
        ? `Running the answer of “${subject}” now`
        : `Queued the answer of “${subject}” at the end of the line`)
      return
    }
    const { reason, retry, gone, full } = includeFailure(post.errorDetails.value)
    const text = full ? `Couldn’t include it: ${reason}.` : `Couldn’t include it: ${reason}. Nothing changed.`
    // A side no longer listed has no item to say it under: the heading says it.
    if (gone) note.value = `Couldn’t include “${subject}”: ${reason}. Nothing changed.`
    else setNote(side.id, { text, retry: retry ? () => void include(side) : undefined })
    announce(`Couldn’t include the answer of “${subject}”: ${reason}`)
  }

  /** M1-25: moves the side to another place in the list, shown at once and put back if the server does not take it. */
  function move(side: SideConversation, where: MoveWhere | number): Promise<void> {
    const run = async () => {
      const conversationId = selectedConvoId.value
      const order = sides.value.map(s => s.id)
      const from = order.indexOf(side.id)
      const to = target(order, from, where)
      if (conversationId == null || from < 0 || to < 0 || to >= order.length || to === from) return
      setNote(side.id, null)
      const next = moved(order, side.id, to)
      const byId = new Map(sides.value.map(s => [s.id, s]))
      sides.value = next.map(id => byId.get(id)!)
      const post = useApiMutation()
      const answer = await post.mutate(`/api/conversations/${conversationId}/sides/${side.id}/move`, {
        method: 'POST',
        body: { to, order },
      })
      if (selectedConvoId.value !== conversationId) return
      if (answer) {
        announce(movedTo(next, side.id))
        return
      }
      await load()
      const { reason, retry, gone } = sideMoveFailure(post.errorDetails.value)
      const subject = firstWords(side.title)
      if (gone) note.value = `Couldn’t move “${subject}”: ${reason}. Nothing changed.`
      else setNote(side.id, { text: `Couldn’t move it: ${reason}. Nothing changed.`, retry: retry ? () => void move(side, to) : undefined })
      announce(`Couldn’t move “${subject}”: ${reason}`)
    }
    const queued = moveChain.then(run)
    moveChain = queued.catch(() => {})
    return queued
  }

  /**
   * Takes the message the operator sent when it starts a side conversation of the open one; the page then leaves it
   * out of the transcript. A bare `/side`, one in a New conversation or in a channel's conversation is the server's to
   * answer as a command.
   */
  function startSide(text: string): boolean {
    const prompt = sidePromptOf(text)
    if (prompt == null || selectedConvoId.value == null || selectedAgentId.value == null || !startsSides.value) return false
    // Sent with a plain space: a no-break space passes `\s` here, and the server, splitting on Character.isWhitespace,
    // would read the whole text as a message and start a turn.
    void start(`/side ${prompt}`)
    return true
  }

  watch(selectedConvoId, () => {
    reads.begin()
    sides.value = []
    loadedFor.value = null
    revealId.value = null
    note.value = null
    notes.value = {}
    known.clear()
    void load()
  }, { immediate: true })

  const { onEvent, onOpen } = useEventBus()
  onEvent('conversation.sides', (data) => {
    const id = (data as { conversationId?: unknown } | null)?.conversationId
    if (id != null && id === selectedConvoId.value) void load()
  })
  onEvent('conversation.busy', (data) => {
    const id = (data as { conversationId?: unknown } | null)?.conversationId
    if (typeof id === 'number' && sides.value.some(s => s.id === id)) void load()
  })
  // The bus replays nothing, so a change published while it was down is read here.
  onOpen(() => void load())

  return {
    sides,
    revealId,
    arrivals,
    note,
    outcomes,
    announcement,
    notes,
    including,
    startSide,
    /** Reads the list again, for a side started elsewhere on this page, which should not wait on the bus. */
    reload: load,
    include,
    move,
    revealed: () => {
      revealId.value = null
    },
  }
}
