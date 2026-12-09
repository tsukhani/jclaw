import { getCurrentScope, onScopeDispose, ref, watch, type Ref } from 'vue'
import { useApiMutation } from '~/composables/useApiMutation'
import { useEventBus } from '~/composables/useEventBus'
import { useLatestRequest } from '~/composables/useLatestRequest'
import type { ApiErrorDetails } from '~/types/api'

/** One side conversation as `GET /api/conversations/{id}/sides` lists it (JF-233, D25; Included is JF-692's). */
export interface SideConversation {
  id: number
  title: string
  state: 'running' | 'answered' | 'failed'
  /** When it started running, was answered, or failed, ISO-8601. */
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
    startSide,
    /** Reads the list again, for a side started elsewhere on this page, which should not wait on the bus. */
    reload: load,
    revealed: () => {
      revealId.value = null
    },
  }
}
