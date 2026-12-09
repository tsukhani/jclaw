import { computed, getCurrentScope, onScopeDispose, ref, watch, type Ref } from 'vue'
import { useApiMutation } from '~/composables/useApiMutation'
import { useEventBus } from '~/composables/useEventBus'
import { useLatestRequest } from '~/composables/useLatestRequest'
import { reportRailContent, type ChatShellApi } from '~/composables/useChatShell'
import type { ApiErrorDetails } from '~/types/api'
import { fetchSideAnswerUsage, type SideAnswerUsageRow } from '~/utils/conversation-messages'
import type { MessageUsage } from '~/utils/usage-cost'

/** One side question and its answer, as `SideThreads.Exchange` is sent. */
export interface BtwExchange {
  id: number
  question: string
  answer: string
  askedAt: string
  /** The side conversation it was continued as (JF-693); null until it is. */
  sideId: number | null
}

/** `GET /api/conversations/{id}/btw`'s answer. */
export interface BtwThread {
  limit: number
  exchanges: BtwExchange[]
}

/** Why a side question went unanswered, in the failed-turn template's parts; a reason of its own has only the first. */
export interface BtwFailure {
  whatBroke: string
  whatToCheck: string | null
  howToRetry: string | null
}

/** What the By the way section lists: the thread's exchanges, then this tab's questions not yet answered. */
export interface BtwEntry {
  key: string
  state: 'answered' | 'pending' | 'error'
  question: string
  askedAt: string
  answer?: string
  failure?: BtwFailure
  /** An answered exchange's side conversation, once it is continued as one; null while it is not. */
  sideId?: number | null
  /** Continue as a side conversation was pressed here and has not answered yet. */
  continuing?: boolean
  /** Why the last Continue as a side conversation pressed here started none. */
  continueFailure?: ContinueFailure
}

/** Why a Continue started no side conversation, and whether Retry can help (M1 F23). */
export interface ContinueFailure {
  reason: string
  retry: boolean
}

/** `POST /api/conversations/{id}/btw/{exchangeId}/side`'s answer: the side, and the thread with the exchange marked. */
interface BtwContinued {
  sideId: number
  thread: BtwThread
}

/** `POST /api/chat/turn`'s answer to a `/btw`. */
interface BtwTurnAnswer {
  status: string
  content?: string
  btw?: BtwExchange
  btwFailure?: BtwFailure
}

// The server reads a command as its name, any `@bot` suffix, then its arguments.
const BTW_COMMAND = /^\/btw(?:@\S*)?\s+(\S[\s\S]*)$/i

/** The question a message asks with `/btw`, or null when it is not one, or names no question. */
export function sideQuestionOf(text: string): string | null {
  return BTW_COMMAND.exec(text.trim())?.[1]?.trim() ?? null
}

export interface UseChatBtwDeps {
  selectedConvoId: Ref<number | null>
  selectedAgentId: Ref<number | null>
  shell: Pick<ChatShellApi, 'setAvailable' | 'expectReport'>
}

/**
 * The open conversation's `/btw` thread (JF-213) for the rail's By the way section. The server holds the thread, so a
 * reload or another tab shows the same one: it is read when the conversation opens, on each `conversation.btw` event
 * and when the bus reconnects. A question this tab asks shows at once as pending, then as its answer, or as why it went
 * unanswered with Retry; those two stay in this tab only, as the server keeps nothing for a question it did not answer.
 *
 * `usages` is what every side answer of the conversation cost, for the context meter (JF-729). The server saves it, so
 * Dismiss and a restart leave it; it is read at the same moments as the thread, and again once a question this tab
 * asked comes back, whatever came of it, so the meter does not wait on the bus.
 */
export function useChatBtw({ selectedConvoId, selectedAgentId, shell }: UseChatBtwDeps) {
  const thread = ref<BtwExchange[]>([])
  const limit = ref<number | null>(null)
  const local = ref<BtwEntry[]>([])
  /** The entry the section brings into view, expanding itself: the operator asked it here and waits on it. */
  const revealKey = ref<string | null>(null)
  /** Bumped when exchanges this tab did not ask arrive, so a collapsed section shows its unseen dot. */
  const arrivals = ref(0)
  /** What the page's live region says for this section; null leaves the region to the page's other news. */
  const announcement = ref<string | null>(null)
  const reads = useLatestRequest()
  /** The open conversation once a read of its thread has answered; null until one has. */
  const loadedFor = ref<number | null>(null)
  /** The exchanges this tab already shows or asked, so a reread tells another tab's arrivals from its own. */
  const known = new Set<number>()
  const usages = ref<MessageUsage[]>([])
  const usageReads = useLatestRequest()
  /** The exchanges this tab is continuing as side conversations, by id. */
  const continuing = ref<ReadonlySet<number>>(new Set())
  /** Why a Continue pressed here started no side conversation, by exchange id. */
  const continueFailures = ref<Readonly<Record<number, ContinueFailure>>>({})

  const entries = computed<BtwEntry[]>(() => [
    ...thread.value.map(x => ({
      key: `x${x.id}`,
      state: 'answered' as const,
      question: x.question,
      askedAt: x.askedAt,
      answer: x.answer,
      sideId: x.sideId ?? null,
      continuing: continuing.value.has(x.id),
      continueFailure: continueFailures.value[x.id],
    })),
    ...local.value,
  ])

  let announceTimer: ReturnType<typeof setTimeout> | undefined
  if (getCurrentScope()) onScopeDispose(() => clearTimeout(announceTimer))
  function announce(text: string) {
    // Emptied first, then filled: a region that already holds these words, as after a Retry failing as before or a
    // second answer, would not change, and a screen reader says nothing. Handed back to the page after a while.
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
    let read: BtwThread
    try {
      read = await $fetch<BtwThread>(`/api/conversations/${id}/btw`)
    }
    catch {
      // The thread shown stays: an unread thread is not an empty one.
      return
    }
    if (!reads.isCurrent(token) || selectedConvoId.value !== id) return
    apply(read, id)
  }

  function apply(read: BtwThread, id: number) {
    const exchanges = Array.isArray(read.exchanges) ? read.exchanges : []
    let foreign = false
    for (const x of exchanges.filter(x => !known.has(x.id))) {
      // The bus can bring this tab's own answer before its request answers: it replaces the pending entry, and the
      // request's answer still announces it.
      const asked = local.value.find(e => e.state === 'pending' && e.question === x.question)
      if (asked) settle(asked.key, null)
      else foreign = true
      known.add(x.id)
    }
    if (foreign) arrivals.value++
    // A Continue's failure outlives neither its exchange nor a side started elsewhere: deleting that side unmarks the
    // exchange, and the line would come back about an attempt that has since succeeded.
    const kept: Record<number, ContinueFailure> = {}
    for (const x of exchanges) {
      const failure = continueFailures.value[x.id]
      if (x.sideId == null && failure) kept[x.id] = failure
    }
    continueFailures.value = kept
    thread.value = exchanges
    limit.value = read.limit
    loadedFor.value = id
  }

  async function loadUsage() {
    const token = usageReads.begin()
    const id = selectedConvoId.value
    if (id == null) return
    let rows: SideAnswerUsageRow[]
    try {
      rows = await fetchSideAnswerUsage(id)
    }
    catch {
      // The side answers counted stay: an unread list is not an empty one.
      return
    }
    if (!usageReads.isCurrent(token) || selectedConvoId.value !== id) return
    usages.value = Array.isArray(rows) ? rows.map(row => row.usage) : []
  }

  function keep(exchange: BtwExchange) {
    known.add(exchange.id)
    if (!thread.value.some(x => x.id === exchange.id)) thread.value = [...thread.value, exchange]
  }

  function settle(key: string, change: Partial<BtwEntry> | null) {
    local.value = change
      ? local.value.map(e => (e.key === key ? { ...e, ...change } : e))
      : local.value.filter(e => e.key !== key)
  }

  async function ask(text: string, question: string, key: string = crypto.randomUUID()) {
    const conversationId = selectedConvoId.value
    const agentId = selectedAgentId.value
    if (conversationId == null || agentId == null) return
    const pending: BtwEntry = { key, state: 'pending', question, askedAt: new Date().toISOString() }
    local.value = local.value.some(e => e.key === key)
      ? local.value.map(e => (e.key === key ? pending : e))
      : [...local.value, pending]
    revealKey.value = key
    const post = useApiMutation()
    const answer = await post.mutate<BtwTurnAnswer>('/api/chat/turn', {
      method: 'POST',
      body: { agentId, conversationId, message: text },
    })
    // Another conversation opened meanwhile: an answer is in that one's thread, and its next read shows it there.
    if (selectedConvoId.value !== conversationId) return
    if (answer && answer.status !== 'command') {
      // The server read no side question and runs it as a message, which the transcript's stream shows.
      settle(key, null)
      return
    }
    // Even a question left unanswered may have been paid for, as when the model wrote nothing.
    void loadUsage()
    const failure = failureOf(answer, post.errorDetails.value)
    if (answer?.btw) {
      // A Dismiss while it was asked took its entry away; the server kept the answer, so it shows as every tab shows it.
      keep(answer.btw)
      settle(key, null)
      announce('Side answer ready')
      revealKey.value = `x${answer.btw.id}`
      return
    }
    if (!local.value.some(e => e.key === key)) return
    settle(key, { state: 'error', failure })
    announce(`Side question not answered: ${failure.whatBroke}`)
    revealKey.value = key
  }

  /**
   * Takes the message the operator sent when it asks a side question about an open conversation; the page then leaves
   * it out of the transcript. A bare `/btw`, or one in a New conversation, is the server's to answer as a command.
   */
  function askSide(text: string): boolean {
    const question = sideQuestionOf(text)
    if (question == null || selectedConvoId.value == null || selectedAgentId.value == null) return false
    // Sent with a plain space: a no-break space (Option+Space) passes `\s` here, and the server, splitting on
    // Character.isWhitespace, would read the whole text as a message and start a turn.
    void ask(`/btw ${question}`, question)
    return true
  }

  /**
   * Continues the answered exchange `key` as a side conversation (JF-693) and gives the side's id, or null when none
   * started, which its entry then says why. The server marks the exchange with its side, which every tab shows.
   */
  async function continueAsSide(key: string): Promise<number | null> {
    const conversationId = selectedConvoId.value
    const exchange = thread.value.find(x => `x${x.id}` === key)
    if (conversationId == null || !exchange || exchange.sideId != null || continuing.value.has(exchange.id)) return null
    const { [exchange.id]: _, ...others } = continueFailures.value
    continueFailures.value = others
    continuing.value = new Set([...continuing.value, exchange.id])
    const post = useApiMutation()
    let answer: BtwContinued | null
    try {
      answer = await post.mutate<BtwContinued>(`/api/conversations/${conversationId}/btw/${exchange.id}/side`, { method: 'POST' })
    }
    finally {
      continuing.value = new Set([...continuing.value].filter(id => id !== exchange.id))
    }
    if (selectedConvoId.value !== conversationId) return null
    if (answer) {
      // A read begun before the mark would answer without it.
      reads.begin()
      apply(answer.thread, conversationId)
      announce('Continued as a side conversation')
      return answer.sideId
    }
    const failure = continueFailureOf(post.errorDetails.value)
    // An exchange the server no longer keeps stays, with this reason under it, until the next read drops it (M1 F23):
    // dropping it now would take the reason off the screen and the focus of the pressed Continue with it.
    continueFailures.value = { ...continueFailures.value, [exchange.id]: failure }
    announce(failure.reason)
    return null
  }

  function retry(key: string) {
    const entry = local.value.find(e => e.key === key && e.state === 'error')
    if (entry) void ask(`/btw ${entry.question}`, entry.question, key)
  }

  async function dismiss() {
    const id = selectedConvoId.value
    if (id == null) return
    const del = useApiMutation()
    const read = await del.mutate<BtwThread>(`/api/conversations/${id}/btw`, { method: 'DELETE' })
    if (selectedConvoId.value !== id) return
    if (!read) {
      announce(`Couldn't dismiss the side answers: ${del.error.value ?? 'JClaw didn\'t answer'}`)
      return
    }
    reads.begin()
    thread.value = []
    local.value = []
    limit.value = read.limit
    announce('Side answers dismissed')
  }

  watch(selectedConvoId, () => {
    reads.begin()
    usageReads.begin()
    thread.value = []
    local.value = []
    limit.value = null
    revealKey.value = null
    usages.value = []
    continueFailures.value = {}
    known.clear()
    loadedFor.value = null
    void load()
    void loadUsage()
  }, { immediate: true })

  reportRailContent(shell, 'btw', selectedConvoId, () => entries.value.length > 0, loadedFor)

  const { onEvent, onOpen } = useEventBus()
  onEvent('conversation.btw', (data) => {
    const id = (data as { conversationId?: unknown } | null)?.conversationId
    if (id != null && id === selectedConvoId.value) {
      void load()
      void loadUsage()
    }
  })
  // The bus replays nothing, so a change published while it was down is read here.
  onOpen(() => {
    void load()
    void loadUsage()
  })

  return {
    entries,
    limit,
    usages,
    revealKey,
    arrivals,
    announcement,
    askSide,
    retry,
    continueAsSide,
    dismiss,
    revealed: () => {
      revealKey.value = null
    },
  }
}

/**
 * M1 F23's line for a Continue the server did not take. Only a refusal in the API's envelope says its own reason: the
 * message of anything else is the transport's, naming the request, as is a 5xx's from Play's error page.
 */
export function continueFailureOf(error: ApiErrorDetails | null): ContinueFailure {
  const status = error?.status ?? null
  if (status == null) return { reason: 'JClaw didn\'t answer, so no side conversation started.', retry: true }
  if (status >= 500) return { reason: 'JClaw couldn\'t save it, so no side conversation started.', retry: true }
  if (error?.code != null && error.message) return { reason: error.message, retry: false }
  return { reason: 'JClaw refused it, so no side conversation started.', retry: false }
}

function failureOf(answer: BtwTurnAnswer | null, error: ApiErrorDetails | null): BtwFailure {
  if (answer?.btwFailure) {
    return { whatBroke: answer.btwFailure.whatBroke, whatToCheck: answer.btwFailure.whatToCheck, howToRetry: answer.btwFailure.howToRetry }
  }
  if (answer) return { whatBroke: answer.content || 'The side question was not answered.', whatToCheck: null, howToRetry: null }
  if (error?.template) return { ...error.template }
  if (error?.status == null) return { whatBroke: 'JClaw didn\'t answer, so the side question was not asked.', whatToCheck: null, howToRetry: null }
  return { whatBroke: error.message, whatToCheck: null, howToRetry: null }
}
