import { onScopeDispose, ref, watch, type Ref } from 'vue'
import { useLatestRequest } from '~/composables/useLatestRequest'
import { splitQuotedReply } from '~/utils/quoted-reply'

/** A message waiting in the conversation's queue, as GET /api/conversations/{id}/queue lists it. */
export interface QueuedMessageView {
  /** The server's id for it, which the Queue panel's writes name (JF-228); absent on a send shown before a read lists it. */
  id?: number
  text: string
  attachmentNames: string[]
  /** Its place in line, 1 for the next to run. */
  position: number
  /** Held back until resumed: it keeps its place and the line runs on past it. */
  paused?: boolean
  queuedAt?: string
  /**
   * On a Telegram, Slack or WhatsApp conversation, the turn that answers it, 1 for the next: messages sharing one are
   * answered together, as one reply (JF-690). Null elsewhere, where each runs as its own.
   */
  batch?: number | null
  /** The operator sent it from Chat; on a channel conversation the rest are its senders'. */
  fromChat?: boolean
  /** On a sender's message, their display name as the channel sent it (JF-889); null when it sent none. */
  senderName?: string | null
  /**
   * Its Steer into the running reply (JF-205): the form while it waits for that reply's next model call, `missed` once
   * the reply made its last one, so it runs as its own turn. Null when not steered into the reply running now.
   */
  steer?: SteerForm | 'missed' | null
  /** Why a Steer into the running reply would be refused; null when it would be taken, or nothing runs. */
  steerRefusal?: 'attachments' | 'not_yours' | null
  /** The kind its row is saved with, as a side conversation's included answer's is (JF-692); null for a plain request. */
  messageKind?: string | null
  /** The metadata its row is saved with beside `messageKind`. */
  metadata?: unknown
}

/** The two ways a waiting request joins the running reply (JF-205 D16). */
export type SteerForm = 'redirect' | 'ask'

/** The request the running turn answers; `text` is null for a turn a subagent result started. */
export interface RunningRequestView {
  /** The id Run now names, so a turn that ended meanwhile is never the one stopped. */
  turn: number
  text: string | null
  attachmentNames: string[]
  startedAt: string
  /** What started the background work whose result the turn runs (JF-205, M1-13); null for a request. */
  startedBy?: RunningOrigin | null
}

/** The task, subagent run or scrape whose result a running turn answers; `name` is null when it has none. */
export interface RunningOrigin {
  kind: 'task' | 'subagent' | 'scrape'
  name: string | null
}

/** A request answered in the conversation, which the Queue panel shows grayed out for a while (JF-689 D4). */
export interface AnsweredRequestView {
  id: number
  text: string
  attachmentNames: string[]
  answeredAt: string
}

/** A request whose reply a stop cut short, kept until queued again or dismissed (JF-689 D1, D2). */
export interface InterruptedRequestView {
  id: number
  text: string
  attachmentNames: string[]
  /** The words of the request that ran in its place; null for a plain Stop. */
  interruptedFor: string | null
  interruptedAt: string
  /** The stop marker written under its partial reply; null when the stop came before its request was saved. */
  markerMessageId: number | null
}

/** GET /api/conversations/{id}/queue. */
export interface ConversationQueueStatus {
  busy: boolean
  queueSize?: number
  /** Whether the operator's Stop can stop the running turn: any but an app conversation's (JF-202, JF-197b). */
  stoppable?: boolean
  /** Whether Stop drops the messages queued behind the turn, as on a voice conversation; on every other the next runs. */
  stopDropsQueue?: boolean
  pending?: QueuedMessageView[]
  /** How many `/queue clear`s have dropped a queued message: a read after one lists fewer, as after a hand-over (JF-227). */
  clears?: number
  running?: RunningRequestView | null
  /** How many may wait, paused ones included; a Chat send past it is refused (JF-228 D6). */
  limit?: number
  /** The conversation's channel: only a web conversation's line is the operator's to change. */
  channel?: string
  /** The Telegram bot's username or the Slack bot's name the line waits on (JF-889); null when not known. */
  bot?: string | null
  /** The zone Settings shows times in (app.timezone, else the server's): the Queue panel's sent times use it (M1 D39). */
  timezone?: string
  /** Each Chat send stops the running reply and runs next (JF-689 D9); only ever true on a web conversation. */
  alwaysInterrupt?: boolean
  /** Newest first. */
  answered?: AnsweredRequestView[]
  /** How long until the answered requests clear, as the server counts it, once nothing runs or waits; null while something does. */
  answeredClearsInMs?: number | null
  /** Newest first. */
  interrupted?: InterruptedRequestView[]
}

export interface UseChatQueueDeps {
  selectedConvoId: Ref<number | null>
  /** True while the conversation stream reports a turn, which then renders it. */
  streaming: Ref<boolean>
  /** Whether the conversation stream is up; while it is down, no turn's init comes to end a held Queued row. */
  streamUp?: Ref<boolean>
}

export interface UseChatQueue {
  /** From the last read: whether Stop can stop the running turn. */
  stoppable: Ref<boolean>
  /** From the last read: every message queued behind the turn, a waiting subagent result included, which `pending` leaves out. */
  queueSize: Ref<number>
  /** From the last read: whether Stop drops those messages rather than running the next one. */
  stopDropsQueue: Ref<boolean>
  /** The queued messages, from the last read, or a send the server just answered queued. */
  pending: Ref<QueuedMessageView[]>
  /**
   * The line as the last read listed it, never held for a turn's init as `pending` is: the Queue panel shows the server's
   * line, the running request apart from it.
   */
  line: Ref<QueuedMessageView[]>
  running: Ref<RunningRequestView | null>
  limit: Ref<number>
  /** The open conversation's channel, from the last read; null until one lands. */
  channel: Ref<string | null>
  /** The bot its messages wait on, from the last read; null while not known. */
  bot: Ref<string | null>
  /** The zone Settings shows times in, from the last read; null, the browser's, until one lands. */
  timezone: Ref<string | null>
  /** The open conversation once a read of its queue has answered; null until one has. */
  loadedFor: Readonly<Ref<number | null>>
  alwaysInterrupt: Ref<boolean>
  answered: Ref<AnsweredRequestView[]>
  interrupted: Ref<InterruptedRequestView[]>
  /**
   * Read the queue now: the answer of the read the page shows, so a read a newer one overtook settles with that one;
   * null when the read failed or the operator switched conversations meanwhile. `init` marks the read a turn's `init`
   * makes once its rows are in, which may drop the message that turn took from the queue.
   */
  readQueue: (opts?: { init?: boolean }) => Promise<ConversationQueueStatus | null>
  /** Show a message the server just queued until the next read lists it. */
  showQueued: (message: QueuedMessageView) => void
  /** A turn began: until its own read lands, Stop may not show from the turn before it. */
  clearStoppable: () => void
}

/**
 * The open conversation's queue, read from GET /api/conversations/{id}/queue on open, after each turn, and whenever the
 * conversation stream asks: on its open, on each turn's `init`, and on each `queue` cue, which the server sends as the
 * queue changes (JF-208). A cue only asks for a read: two threads' changes can be sent out of order.
 */
export function useChatQueue(deps: UseChatQueueDeps): UseChatQueue {
  const { selectedConvoId, streaming } = deps
  const stoppable = ref(false)
  const queueSize = ref(0)
  const stopDropsQueue = ref(false)
  const pending = ref<QueuedMessageView[]>([])
  const line = ref<QueuedMessageView[]>([])
  const running = ref<RunningRequestView | null>(null)
  const limit = ref(20)
  const channel = ref<string | null>(null)
  const bot = ref<string | null>(null)
  const timezone = ref<string | null>(null)
  const loadedFor = ref<number | null>(null)
  const alwaysInterrupt = ref(false)
  const answered = ref<AnsweredRequestView[]>([])
  const interrupted = ref<InterruptedRequestView[]>([])
  const reads = useLatestRequest()
  // The server clears the answered requests on the first read once their time is up, and nothing cues one then. Timed by
  // the span the server measured, not an instant read against this browser's clock, which may run ahead of the server's
  // and would reread every second until the server's caught up; the second past it covers the read's own trip.
  let answeredTimer: ReturnType<typeof setTimeout> | undefined
  function readWhenAnsweredClear(inMs: number | null | undefined) {
    clearTimeout(answeredTimer)
    answeredTimer = undefined
    if (inMs == null) return
    answeredTimer = setTimeout(() => void refresh(), inMs + 1_000)
  }
  onScopeDispose(() => clearTimeout(answeredTimer))
  /** The `clears` of the last read applied to this conversation; null until one is. */
  let appliedClears: number | null = null
  let latestRead: Promise<ConversationQueueStatus | null> = Promise.resolve(null)

  function refresh(init = false): Promise<ConversationQueueStatus | null> {
    latestRead = readOnce(init)
    return latestRead
  }

  async function readOnce(init: boolean): Promise<ConversationQueueStatus | null> {
    const token = reads.begin()
    const convoId = selectedConvoId.value
    if (convoId == null) {
      stoppable.value = false
      queueSize.value = 0
      stopDropsQueue.value = false
      pending.value = []
      forgetLine()
      return null
    }
    let status: ConversationQueueStatus | null
    try {
      status = await $fetch<ConversationQueueStatus>(`/api/conversations/${convoId}/queue`)
    }
    catch {
      status = null
    }
    if (selectedConvoId.value !== convoId) return null
    // Its answer is not what the page shows: a caller waiting to act on the line it read gets the one that is.
    if (!reads.isCurrent(token)) return latestRead
    if (status) {
      const busy = status.busy === true
      stoppable.value = status.stoppable === true
      queueSize.value = status.queueSize ?? 0
      stopDropsQueue.value = status.stopDropsQueue === true
      const next = status.pending ?? []
      const clears = status.clears ?? 0
      // A message leaves the list when its turn takes it, before that turn's init brings its saved row: kept until then.
      // A send can join the line as one leaves it, so the list need not be shorter. A clear removes one too, but for
      // good, so a read whose `clears` moved is never held.
      const listed = new Set(next.map(q => q.id))
      const taken = next.length < pending.value.length || pending.value.some(p => p.id != null && !listed.has(p.id))
      const held = busy && !init && deps.streamUp?.value !== false && taken && clears === appliedClears
      if (!held) pending.value = next
      appliedClears = clears
      line.value = next
      running.value = status.running ?? null
      limit.value = status.limit ?? 20
      channel.value = status.channel ?? null
      bot.value = status.bot ?? null
      timezone.value = status.timezone ?? null
      alwaysInterrupt.value = status.alwaysInterrupt === true
      answered.value = status.answered ?? []
      interrupted.value = status.interrupted ?? []
      readWhenAnsweredClear(status.answeredClearsInMs)
      loadedFor.value = convoId
    }
    return status
  }

  function forgetLine() {
    line.value = []
    running.value = null
    channel.value = null
    bot.value = null
    alwaysInterrupt.value = false
    answered.value = []
    interrupted.value = []
    readWhenAnsweredClear(null)
    loadedFor.value = null
  }

  watch(selectedConvoId, () => {
    stoppable.value = false
    queueSize.value = 0
    stopDropsQueue.value = false
    pending.value = []
    forgetLine()
    appliedClears = null
    void refresh()
  }, { immediate: true })
  // Each turn's end: a message queued behind it may run on before its init arrives.
  watch(streaming, (now, was) => {
    if (was && !now) void refresh()
  })

  // A read can list the message before the send's answer arrives; it carries the quote the server folded in. A request
  // held for its turn's init has left the line, so a send with its words and place is another.
  function showQueued(message: QueuedMessageView) {
    const shown = new Set(pending.value.flatMap(p => (p.id == null ? [] : [p.id])))
    const listed = line.value.some(l => l.id != null && shown.has(l.id) && l.position === message.position
      && (splitQuotedReply(l.text)?.reply ?? l.text) === message.text)
    if (listed) return
    pending.value = [...pending.value, message]
    queueSize.value++
  }

  return {
    stoppable,
    queueSize,
    stopDropsQueue,
    pending,
    line,
    running,
    limit,
    channel,
    bot,
    timezone,
    loadedFor,
    alwaysInterrupt,
    answered,
    interrupted,
    readQueue: opts => refresh(opts?.init === true),
    showQueued,
    clearStoppable: () => {
      stoppable.value = false
    },
  }
}
