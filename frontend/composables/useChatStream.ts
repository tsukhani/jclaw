import { nextTick, onUnmounted, ref, triggerRef, watch, type Ref, type ShallowRef } from 'vue'
import type { CommandPick, PendingOverrides } from '~/composables/useAgentModel'
import { useStreamMarkdownRender } from '~/composables/useStreamMarkdownRender'
import type { UploadedAttachment } from '~/composables/useChatAttachments'
import type { ConversationQueueStatus, QueuedMessageView } from '~/composables/useChatQueue'
import type { MergeSavedRowsOptions } from '~/composables/useChatSavedRows'
import { useConversationStream, type TurnFrame } from '~/composables/useConversationStream'
import { useEventBus } from '~/composables/useEventBus'
import { apiErrorDetails } from '~/composables/useApiMutation'
import type { ChatQuote, ChecklistItem, Message, MessageAttachment, ToolCall, ToolCallResultStructured } from '~/types/api'
import { checklistFromCall, checklistFromCue } from '~/utils/checklist'
import type { MessageRoute } from '~/utils/usage-cost'

/**
 * The chat page's send flow and turn renderer (JCLAW-690 stage 4g; JF-202). A send posts to `POST /api/chat/turn`,
 * which answers once the turn has started or queued; every turn of the open conversation, the tab's own included,
 * then renders the same way from the conversation stream (useConversationStream): its `init` opens the in-flight
 * bubble, its frames fill it, and its terminal frame (`complete`, `error` or `stopped`) ends it and reconciles with the
 * saved rows. Composes {@link useStreamMarkdownRender} for the throttled bubble HTML.
 *
 * `streaming` and `streamReasoning` are passed IN rather than owned: they are cross-cutting shared state (useChatScroll
 * pins the reasoning body off them, useMediaGenPolling tears down on streaming-end, displayMessages/isEmptyChat and the
 * template read `streaming`), and those composables are constructed before this one. `streaming` means the stream has
 * a turn open. `followedConvoId` names the conversation the stream follows; the page sets it once a conversation's rows
 * have loaded and clears it before the next load, and a send that creates a conversation sets it here.
 */

// Local fields a streaming bubble carries beyond the persisted Message shape.
interface StreamingMessage extends Message {
  _thinkingInProgress?: boolean
}

interface ToolCallEvent {
  id: string
  name: string
  icon?: string
  arguments?: string
  resultText?: string | null
  resultStructured?: ToolCallResultStructured | null
  // JCLAW-228/562: the tool produced inline attachments (generate_image's image, diarize_audio's
  // per-speaker voice clips); the backend ships them so they render live on the streaming bubble
  // (not only after a reload).
  generatedAttachments?: MessageAttachment[]
}

/**
 * `POST /api/chat/turn`'s answer (JF-202). `interrupting`: Always interrupt stopped the running reply for it, so it runs
 * next and stays where it was sent, as a started one does (JF-689).
 */
interface TurnAnswer {
  status: 'started' | 'queued' | 'interrupting' | 'command'
  conversationId: number | null
  position?: number
  content?: string
  /** A command's reply is a saved row the page may pair its copy with. */
  saved?: boolean
  /** The pick a command typed in a fresh chat made, which that chat holds until its first message. */
  pick?: CommandPick
  /** A `/compact` that stored a summary: the prompt's tokens before and after, as the meter counts them, and how long it took. */
  compaction?: { tokensBefore: number, tokensAfter: number, ms: number }
}

/** What the compaction card shows: a compaction under way, one that just finished, or one that stored no summary. */
export interface CompactionCard {
  phase: 'start' | 'done' | 'skipped'
  /** The prompt's tokens when it began, as the meter counts them; null for a `/compact` the bus has not reached. */
  tokensBefore: number | null
  tokensAfter?: number
  /** Rows summarized so far and in all; set from the start frame, done at 0; absent for a `/compact` the bus has not reached. */
  done?: number
  total?: number
  /** Set once the rows are summarized and the oldest summaries are being merged into one, with how many. */
  stage?: 'merging'
  summaries?: number
  ms?: number
  /** Why a skipped compaction stored no summary, as the server words it. */
  reason?: string
}

/** A compaction frame's body, as the server's CompactionProgress writes it. */
type CompactionFrame = Record<string, number | string>

const COMPACT_COMMAND = /^\/compact(\s|$)/i
/** How long the finished card stays before it clears itself. */
const COMPACTION_DONE_MS = 10_000
/** A call of the open round as it starts, which ParallelToolExecutor sends as a status's content (JF-713). */
interface ToolStart {
  id: string
  name: string
  icon?: string
  arguments?: string
}

/** A call as it ends, before its round is saved: the result the round then saves, an error's included. */
interface ToolEnd {
  id: string
  resultText: string
  resultStructured?: ToolCallResultStructured
}

/**
 * The turn the stream has open: its bubble, the SSE id of its `init`, which a replay of the same turn repeats, and the
 * id the server gave the turn, which Stop and a typed `/stop` name so that one landing after it ended stops nothing
 * (JF-226); null when its `init` carried none.
 */
interface OpenTurn {
  bubble: StreamingMessage
  initId: string
  turnId: number | null
  /** A tool call came since the bubble's last text, so the next text is a later round's. */
  callSinceText?: boolean
  /**
   * The bubble's calls whose round has not been saved, by id, in the order they started: a stop drops such a round, so
   * they go when the turn ends. A turn's ids need not be unique, as an inline child's call can share its parent's, so a
   * frame finds its call's row here and never by id in the bubble.
   */
  unsaved: Map<string, ToolCall[]>
}

/**
 * What goes between the shown text and a later round's first text. A token carries no mark of the round it
 * belongs to, so without this the two rounds' sentences run together ("reused downstream.Inputs validate").
 */
function roundBreak(shown: string, next: string): string {
  if (!shown || shown.endsWith('\n\n') || /^\s/.test(next)) return ''
  return shown.endsWith('\n') ? '\n' : '\n\n'
}

/**
 * A New Chat's sends: the newest still waiting on its answer, the conversation an answered one made, and whether the
 * view on the chat has closed.
 */
interface NewChat {
  latest: Promise<number | null> | null
  created: number | null
  left: boolean
}

/** A `/compact` this tab sent, until its answer: `ended` once the bus has said how it ended. */
interface CompactSend {
  conversationId: number | null
  sent: Message
  request: Promise<unknown>
  ended: boolean
}

// A /stop as the server reads one: the command, any `@bot` suffix, then whitespace or nothing.
const STOP_COMMAND = /^\/stop(?:@\S*)?(?:\s|$)/i

export interface UseChatStreamDeps {
  messages: ShallowRef<Message[]>
  selectedConvoId: Ref<number | null>
  /** The chat the page's link names, until it is found; null for a page opened with none. */
  openingId?: Readonly<Ref<number | null>>
  subagentTranscript: Ref<{ agentId: number, agentName: string } | null>
  selectedAgentId: Ref<number | null>
  /** Cross-cutting shared refs owned by the page (scroll/media also read them). */
  streaming: Ref<boolean>
  streamReasoning: Ref<string>
  /** The conversation the stream follows; null closes it. */
  followedConvoId: Ref<number | null>
  /**
   * JF-784: the conversation the shown rows are of, which a quote taken from them names. A send's answer can follow a
   * conversation whose rows never loaded, so this moves with it only when the rows shown are a new chat's own.
   */
  rowsConvoId?: Ref<number | null>
  input: Ref<string>
  chatInput: Ref<HTMLTextAreaElement | null>
  attachedFiles: Ref<File[]>
  attachError: Ref<string | null>
  attachmentPreviews: Ref<Map<File, string>>
  uploadAttachments: (agentId: number, files: File[]) => Promise<UploadedAttachment[]>
  /** For the operator's own send: scrolls whatever the reader's position. */
  scrollToBottom: () => void
  /** For a turn's frames: scrolls a reader at the bottom only (useChatScroll); defaults to scrollToBottom. */
  followToBottom?: () => void
  /** Opens a conversation as the page's load does (useChatConversation's loadConversation). */
  openConversation?: (id: number) => Promise<void>
  /** Written here: whether the conversation stream is up, which the queue read's hold rule needs. */
  streamUp?: Ref<boolean>
  /** Mirrors the stream's `replaying`: its frames are the running turn's past until the server says it caught up. */
  streamReplaying?: Ref<boolean>
  focusInput: () => void
  imageGenTurnKey: Ref<string | null>
  startImageProgressPolling: () => void
  browserSetupTurnKey: Ref<string | null>
  startBrowserSetupPolling: () => void
  startVideoPolling: () => void
  /** Fetches the rows saved since the last read and merges them in server order (useChatSavedRows). */
  mergeSavedRows: (opts?: MergeSavedRowsOptions) => Promise<void>
  /** Reads the conversation's queue: busy, stoppable, the queued messages (useChatQueue). */
  readQueue: (opts?: { init?: boolean }) => Promise<ConversationQueueStatus | null>
  /** Shows a message the server just queued until the next queue read lists it. */
  showQueued: (message: QueuedMessageView) => void
  /** Whether the last merge held back a saved row for a send not yet answered (useChatSavedRows). */
  holdingRows?: () => boolean
  /** Hides Stop until a new turn's own queue read says whether it applies (useChatQueue). */
  clearStoppable?: () => void
  /** JCLAW-1196: picks made on a fresh chat, carried by the message that creates its conversation. */
  pendingOverrides?: { readonly value: PendingOverrides | null }
  /** Holds a command's pick for the fresh chat, as the picker does (useAgentModel). */
  applyPick?: (pick: CommandPick) => void
  /** JCLAW-1299: the message the next send replies to; cleared once sent. */
  quote?: Ref<ChatQuote | null>
  refreshConversations: () => Promise<void> | void
  refreshAgents: () => Promise<void> | void
  /**
   * JCLAW-1569: the list the turn in flight last set, or a `checklist` cue carried after it ended; cleared when a turn
   * starts, when the stored row takes over.
   */
  liveChecklist?: Ref<ChecklistItem[] | null>
  /**
   * Takes a `/btw` side question (useChatBtw) or a `/side` conversation (useChatSides), which the rail shows apart from
   * the transcript; true when it took it.
   */
  askSide?: (text: string) => boolean
}

export interface UseChatStream {
  streamContent: Ref<string>
  streamStatus: Ref<string>
  /**
   * The open turn's calls that have started and not ended, by id, in the order they started, an id as often as calls
   * sharing it run. A round's tool_call frames come together once its last call ends, so only each call's own start and
   * end tell which still run (JF-713).
   */
  unfinishedCalls: Ref<readonly string[]>
  /** The compaction card above the composer, or null when none is under way or just done. */
  compaction: Ref<CompactionCard | null>
  /** True once a summary stored after the latest reply lands, until the next reply, which is the first to read it. */
  summarizedSinceReply: Ref<boolean>
  /** Counts the summaries stored outside a turn for the open conversation, so its row is read again after each. */
  compactedTick: Ref<number>
  /**
   * How many earlier messages the context-window trim left out of the open or last turn's request, its resend's
   * included; null when it left none out.
   */
  contextTrim: Ref<number | null>
  /**
   * The last send was refused because the line is full (M1-75, D6), and the box holds it again; the page clears it once
   * the line has room. Cleared by the next send and by leaving the conversation.
   */
  queueFull: Ref<boolean>
  streamingMessageKey: Ref<string | null>
  streamContentHtml: Ref<string>
  streamReasoningHtml: Ref<string>
  /** Epoch ms the open turn started, from its `init`, for the progress timer. */
  streamStartedAt: Ref<number | null>
  sendMessage: () => Promise<void>
  /** Sends an earlier message again, and leaves the message box, its files and its quote alone. */
  resendMessage: (text: string, files: File[]) => Promise<void>
  stopStreaming: () => void
  /** New Chat or an agent change: an answer, read or merge for the view being left changes nothing. */
  leaveView: () => void
}

/**
 * Translate uploaded server handles into the shape the chat bubble's
 * optimistic-attachment chips expect (attachmentId → uuid). Returns
 * undefined when there were no uploads so the field is omitted entirely.
 */
function buildOptimisticAttachments(uploaded: UploadedAttachment[]) {
  if (!uploaded.length) return undefined
  return uploaded.map(u => ({
    uuid: u.attachmentId,
    originalFilename: u.originalFilename,
    mimeType: u.mimeType,
    sizeBytes: u.sizeBytes,
    kind: u.kind,
  }))
}

/**
 * Stamp the once-per-turn "thinking started" fields on the first reasoning
 * chunk. Subsequent chunks are no-ops here to avoid Vue reactivity churn.
 */
function markThinkingStartedIfFirst(m: StreamingMessage): boolean {
  if (m._thinkingStartedAt) return false
  m._thinkingStartedAt = Date.now()
  m._thinkingInProgress = true
  m._thinkingDurationMs = null
  m.thinkingCollapsed = false
  return true
}

/**
 * Stamp the reasoning→content transition exactly once. Returns true if
 * the transition fired so the caller can decide whether to triggerRef.
 */
function finalizeThinkingOnTransition(m: StreamingMessage): boolean {
  if (m._thinkingInProgress !== true) return false
  m._thinkingDurationMs = Date.now() - (m._thinkingStartedAt ?? Date.now())
  m._thinkingInProgress = false
  m.thinkingCollapsed = true
  return true
}

/** What the bubble holds before its first frame; a resync rebuilds it from here. */
function clearBubble(m: StreamingMessage) {
  m.content = ''
  m.reasoning = null
  m.usage = null
  delete m.toolCalls
  delete m.toolCallsCollapsed
  delete m.attachments
  delete m._thinkingStartedAt
  delete m._thinkingInProgress
  delete m._thinkingDurationMs
  delete m.thinkingCollapsed
  delete m._route
  delete m._contextTokens
}

function handleStreamErrorEvent(m: StreamingMessage, event: { content?: unknown }) {
  m.content = typeof event.content === 'string' ? event.content : ''
  // A failed turn saves no reply row, so nothing pairs with it and it keeps its place.
  m._local = true
}

/**
 * Whether `r` is a saved row of `bubble`'s turn. A call's id is the provider's, which nothing keeps unique across
 * turns, so a call is matched only on the rows saved after its turn's own message; a bubble whose init named no
 * message matches on every saved row.
 */
function savedRowOfTurn(bubble: Message, r: Message): boolean {
  if (typeof r.id !== 'number') return false
  return typeof bubble._answers !== 'number' || r.id > bubble._answers
}

/**
 * A call no start listed is appended open, its result in view, and the earlier calls close. The block starts open, so
 * activity shows as the first call ends; the reader can close it, and a reload shows it closed.
 */
function appendUnlistedCall(m: StreamingMessage, event: ToolCallEvent) {
  if (!m.toolCalls) {
    m.toolCalls = []
    m.toolCallsCollapsed = false
  }
  for (const prev of m.toolCalls) prev._expanded = false
  m.toolCalls.push({
    id: event.id,
    name: event.name,
    icon: event.icon || 'wrench',
    arguments: event.arguments ?? '',
    resultText: event.resultText ?? null,
    resultStructured: event.resultStructured ?? null,
    _expanded: true,
  })
}

function addGeneratedAttachments(m: StreamingMessage, attachments: MessageAttachment[]) {
  m.attachments ??= []
  for (const att of attachments) {
    if (!m.attachments.some(a => a.uuid === att.uuid)) {
      m.attachments.push(att)
    }
  }
}

export function useChatStream(deps: UseChatStreamDeps): UseChatStream {
  const {
    messages, selectedConvoId, subagentTranscript, selectedAgentId,
    streaming, streamReasoning, followedConvoId, input, chatInput,
    attachedFiles, attachError, attachmentPreviews, uploadAttachments,
    scrollToBottom, focusInput, openConversation,
    imageGenTurnKey, startImageProgressPolling, startVideoPolling,
    browserSetupTurnKey, startBrowserSetupPolling,
    mergeSavedRows, readQueue, showQueued, refreshConversations, refreshAgents,
  } = deps

  const streamStatus = ref('')
  const unfinishedCalls = ref<readonly string[]>([])
  const compaction = ref<CompactionCard | null>(null)
  let compactionTimer: ReturnType<typeof setTimeout> | null = null
  function setCompaction(card: CompactionCard | null) {
    if (compactionTimer) clearTimeout(compactionTimer)
    compactionTimer = null
    compaction.value = card
    if (card?.phase === 'done' || card?.phase === 'skipped') {
      compactionTimer = setTimeout(() => {
        compaction.value = null
      }, COMPACTION_DONE_MS)
    }
  }
  const summarizedSinceReply = ref(false)
  const compactedTick = ref(0)
  const contextTrim = ref<number | null>(null)
  const queueFull = ref(false)
  // A trim frame ahead of an init belongs to the turn that init opens; a turn with none clears the last turn's count.
  let trimmedAhead = false
  // A compaction after a reply runs outside any turn, so no frame carries its card: the bus says when it is stored.
  const { onEvent } = useEventBus()
  onEvent('conversation.compacted', (data) => {
    const event = data as { conversationId?: unknown, rows?: unknown, ms?: unknown } | null
    if (event?.conversationId == null || event.conversationId !== selectedConvoId.value) return
    compactedTick.value++
    void refreshConversations()
    // One finishing while a reply streams may have been read by it, so neither the card nor the note can say.
    if (streaming.value) return
    summarizedSinceReply.value = true
    const rows = Number(event.rows)
    setCompaction({ phase: 'done', tokensBefore: null, ms: Number(event.ms), done: rows, total: rows })
  })
  // _key of the open turn's bubble. The template routes that bubble to streamContentHtml / streamReasoningHtml
  // (throttled markdown render) instead of running the full renderMarkdown pipeline on every token mutation.
  const streamingMessageKey = ref<string | null>(null)
  const streamContent = ref('')
  const streamStartedAt = ref<number | null>(null)

  const {
    streamContentHtml,
    streamReasoningHtml,
    scheduleStreamContentRender,
    scheduleStreamReasoningRender,
    flushStreamRender,
  } = useStreamMarkdownRender(streamContent, streamReasoning, selectedAgentId, messages)

  const followToBottom = deps.followToBottom ?? scrollToBottom
  const { mutate } = useApiMutation()
  // GH-12: the in-flight stop POST; a send waits for it so the backend has released the turn.
  let pendingStop: Promise<unknown> | null = null
  // Settles once the last send made is past its upload: one made while an earlier one's files upload goes out after it.
  let lastUpload: Promise<void> = Promise.resolve()

  let turn: OpenTurn | null = null
  // The id of the last turn the page showed, kept past its terminal: a /stop typed before the next init names it, not
  // the queued message that already runs (JF-226). Cleared with the view.
  let shownTurnId: number | null = null
  // Counts inits, so a read begun before one does not act on a turn it never saw.
  let inits = 0
  // Bumped whenever the stream closes: an answer, read or timer for an earlier view changes nothing.
  let viewGen = 0
  // Sends whose answer has not come: a turn's rows wait for them, so the optimistic row is paired, never doubled.
  const sends = new Set<Promise<unknown>>()
  // The New Chat shown; closing the view replaces it. A send settles with the conversation it created once its answer
  // is applied, a load it started included, and the chat's next send goes there, or, after a command, which creates
  // none, creates it. Once the chat is left nothing from it is placed, but its sends still chain to one conversation.
  let newChat: NewChat = { latest: null, created: null, left: false }
  // This tab's /compact until its answer comes, which the bus may end first.
  let compactSend: CompactSend | null = null
  // The merge a rows cue started, and whether another came while it ran: a child writing into a conversation nothing
  // owns cues every commit, and each merge reads a window that can span a whole run of tool rounds.
  let cueMerge: Promise<void> | null = null
  let cuedAgain = false

  const stream = useConversationStream({ onFrame: dispatchFrame, onOpen: () => void settleIfIdle(), onGiveUp: giveUpTurn })
  watch(stream.up, (up) => {
    if (deps.streamUp) deps.streamUp.value = up
  }, { flush: 'sync', immediate: true })
  watch(stream.replaying, (replaying) => {
    if (deps.streamReplaying) deps.streamReplaying.value = replaying
  }, { flush: 'sync', immediate: true })
  // A stream that gave up, or waits on a retry, tries again once the event bus is back: JClaw is answering again.
  useEventBus().onOpen(() => stream.reopen())

  /** No merge may give the open bubble a saved row's id: it is still streaming, and its reply is not saved yet. */
  const unlessOpenBubble = (m: Message) => m !== turn?.bubble

  /** Reset the bubble buffers the throttled renderer reads. */
  function clearStreamBuffers() {
    streamContent.value = ''
    streamReasoning.value = ''
    streamStatus.value = ''
    streamContentHtml.value = ''
    streamReasoningHtml.value = ''
    unfinishedCalls.value = []
  }

  /** Forget the open turn on this page; the server's turn is untouched. */
  function dropTurn() {
    turn = null
    streaming.value = false
    streamingMessageKey.value = null
    streamStartedAt.value = null
    streamStatus.value = ''
    unfinishedCalls.value = []
  }

  function closeView() {
    viewGen++
    shownTurnId = null
    // Whatever closed the view, a send from it places nothing and holds up no later one.
    newChat.left = true
    newChat = { latest: null, created: null, left: false }
    if (turn) {
      dropTurn()
      clearStreamBuffers()
    }
  }

  // Switching conversations, New Chat or an agent change closes the stream; the page reopens it once rows load.
  watch(followedConvoId, (id) => {
    setCompaction(null)
    contextTrim.value = null
    queueFull.value = false
    trimmedAhead = false
    summarizedSinceReply.value = false
    closeView()
    stream.close()
    if (id != null) stream.open(id)
  }, { flush: 'sync', immediate: true })
  watch(selectedConvoId, (id) => {
    if (id !== followedConvoId.value) followedConvoId.value = null
  }, { flush: 'sync' })

  function leaveView() {
    followedConvoId.value = null
    if (deps.rowsConvoId) deps.rowsConvoId.value = null
    closeView()
    setCompaction(null)
    contextTrim.value = null
    queueFull.value = false
    trimmedAhead = false
  }

  /** One merge at a time for rows cues, and one more after it for all the cues that came while it ran. */
  function mergeOnRowsCue() {
    if (cueMerge) {
      cuedAgain = true
      return
    }
    cueMerge = (async () => {
      try {
        do {
          cuedAgain = false
          await mergeRows()
        } while (cuedAgain && !turn)
      }
      finally {
        cueMerge = null
      }
    })()
  }

  /** Every merge: the open bubble and a send not yet answered pair with nothing, and a bubble drops a call a saved row shows. */
  async function mergeRows(opts: { full?: boolean } = {}) {
    await mergeSavedRows({ ...opts, pairable: unlessOpenBubble })
    dropCallsSavedRowsShow()
  }

  // A round's saved row takes the calls the bubble streamed for it; left on the bubble too, they would show twice.
  function dropCallsSavedRowsShow() {
    let dropped = false
    for (const m of messages.value) {
      if (typeof m.id === 'number' || !m.toolCalls?.some(tc => shownOnSavedRow(m, tc.id))) continue
      const moved = new Set(m.toolCalls.filter(tc => shownOnSavedRow(m, tc.id)).map(tc => tc.id))
      m.toolCalls = m.toolCalls.filter(tc => !moved.has(tc.id))
      // As a saved row taking calls from a block the reader left open opens, so does one taking the open bubble's.
      if (m.toolCallsCollapsed === false) {
        for (const r of messages.value) {
          if (savedRowOfTurn(m, r) && r.toolCalls?.some(tc => moved.has(tc.id))) r.toolCallsCollapsed = false
        }
      }
      dropped = true
    }
    if (dropped) triggerRef(messages)
  }

  /**
   * A request is steered in only after a round's tool results are saved, so every round the bubble streamed before it
   * is on a saved row above it, text and calls alike: the bubble keeps what came after, and nothing shows twice.
   */
  function dropTextSavedRowsShow(m: StreamingMessage, savedText: number) {
    if (!savedText) return
    streamContent.value = streamContent.value.slice(savedText).trimStart()
    m.content = streamContent.value
    flushStreamRender()
  }

  function stopStreaming() {
    if (!streaming.value) return
    const convoId = stream.conversationId.value
    const stopping = turn
    if (convoId != null) {
      // mutate never rejects, so a failed stop cannot block the next send. The server publishes the turn's stopped
      // frame before it answers, but on the stream's own connection, which can land later: a stop that worked ends the
      // turn here. One that found nothing to stop leaves it to the turn's own terminal, or to an idle read.
      const named = stopping?.turnId
      const stop: Promise<unknown> = mutate<{ stopped?: boolean }>(`/api/conversations/${convoId}/stop`,
        { method: 'POST', ...(named != null ? { body: { turn: named } } : {}) })
        .then(async (answer) => {
          if (!answer?.stopped) {
            await settleIfIdle()
            return
          }
          if (stopping && turn === stopping) {
            handleStreamStoppedEvent(stopping.bubble)
            endTurn()
          }
          await readQueue()
        })
        .finally(() => {
          if (pendingStop === stop) pendingStop = null
        })
      pendingStop = stop
    }
    focusInput()
  }

  /**
   * Upload any attached files and return the server-side handles. Sets
   * {@code attachError} and returns null on failure so the caller can bail.
   */
  async function uploadOrReportAttachError(agentId: number, files: File[]): Promise<UploadedAttachment[] | null> {
    if (!files.length) return []
    try {
      return await uploadAttachments(agentId, files)
    }
    catch (e: unknown) {
      // No fallback text: for a network failure the transport's own message says more than a stock phrase.
      attachError.value = 'Upload failed: ' + apiErrorDetails(e).message
      return null
    }
  }

  /** Revoke blob URLs held for the about-to-be-sent attachments. */
  function revokeAttachmentPreviews(pending: File[]) {
    for (const f of pending) {
      const url = attachmentPreviews.value.get(f)
      if (url) URL.revokeObjectURL(url)
      attachmentPreviews.value.delete(f)
    }
  }

  /** Parse a status frame that may carry a usage JSON payload. Returns true if it was consumed as usage. */
  function tryApplyUsageFromStatusContent(m: StreamingMessage, content: string): boolean {
    if (!content.startsWith('{') || !content.includes('"usage"')) return false
    try {
      const parsed = JSON.parse(content)
      if (!parsed.usage) return false
      m.usage = parsed.usage
      triggerRef(messages)
      // The metrics pill renders below the bubble the moment usage lands.
      // Without this scroll the per-token scroller leaves the viewport
      // pinned to the pre-metrics bottom and the user sees a half-cropped
      // stats row.
      followToBottom()
      return true
    }
    catch {
      return false
    }
  }

  /** JCLAW-1222: a `{"route":…}` status frame names the model the router picked, or failed over to. Returns true if consumed. */
  function tryApplyRouteFromStatusContent(m: StreamingMessage, content: string): boolean {
    if (!content.startsWith('{"route"')) return false
    try {
      const parsed = JSON.parse(content) as { route?: MessageRoute }
      if (!parsed.route) return false
      m._route = parsed.route
      triggerRef(messages)
      return true
    }
    catch {
      return false
    }
  }

  /** Parse the context frame the backend sends after every model call, so the meter moves mid-turn. */
  function tryApplyContextFromStatusContent(m: StreamingMessage, content: string): boolean {
    if (!content.startsWith('{"contextTokens"')) return false
    try {
      const parsed = JSON.parse(content) as { contextTokens?: number }
      if (typeof parsed.contextTokens !== 'number') return false
      m._contextTokens = parsed.contextTokens
      triggerRef(messages)
      return true
    }
    catch {
      return false
    }
  }

  /**
   * A `{"compaction":{"phase":…}}` status frame: the card opens at its start, fills as rows are summarized, and ends
   * with the token counts, or with why no summary was stored.
   */
  function applyCompactionFrame(content: string) {
    try {
      const body = (JSON.parse(content) as { compaction?: CompactionFrame }).compaction
      if (body) applyCompaction(body)
    }
    catch {
      // A frame this page cannot read changes nothing on it.
    }
  }

  function applyCompaction(body: CompactionFrame) {
    const current = compaction.value
    if (body.phase === 'start') {
      setCompaction({ phase: 'start', tokensBefore: Number(body.tokensBefore), done: 0, total: Number(body.rows) })
    }
    else if (body.phase === 'progress' && current?.phase === 'start') {
      setCompaction(body.stage === 'merging'
        ? { ...current, stage: 'merging', summaries: Number(body.summaries) }
        : { ...current, done: Number(body.done), total: Number(body.total) })
    }
    else if (body.phase === 'done') {
      setCompaction({ phase: 'done', tokensBefore: Number(body.tokensBefore), tokensAfter: Number(body.tokensAfter),
        ms: Number(body.ms), done: current?.total, total: current?.total })
    }
    else if (body.phase === 'skipped') {
      setCompaction({ phase: 'skipped', tokensBefore: current?.tokensBefore ?? null,
        ...(typeof body.reason === 'string' && body.reason ? { reason: body.reason } : {}) })
    }
  }

  // A /compact runs inside its request, which no stream carries and which can be lost while the command runs on: the
  // server publishes its frames on the bus (JF-429), and its reply as a row saved outside the stream.
  onEvent('conversation.compaction', (data) => {
    const event = data as { conversationId?: unknown, compaction?: CompactionFrame } | null
    if (event?.conversationId == null || event.conversationId !== selectedConvoId.value || !event.compaction) return
    applyCompaction(event.compaction)
    const ended = event.compaction.phase === 'done' || event.compaction.phase === 'skipped'
    if (ended && compactSend?.conversationId === event.conversationId) endCompactSend(compactSend)
  })

  /** The bus says this tab's /compact has ended: its answer may never come, so nothing waits on it any more. */
  function endCompactSend(pending: CompactSend) {
    pending.ended = true
    sends.delete(pending.request)
    if (pending.sent._sending) {
      delete pending.sent._sending
      triggerRef(messages)
    }
    void refreshConversations()
  }

  /**
   * A `{"contextTrim":{"dropped":N}}` status frame: the trim left N earlier messages in all out of the turn's request,
   * from its prologue ahead of the init or from a resend mid-turn, which counts the prologue's too.
   */
  function applyTrimFrame(content: string) {
    try {
      const dropped = Number((JSON.parse(content) as { contextTrim?: { dropped?: unknown } }).contextTrim?.dropped)
      if (!Number.isInteger(dropped) || dropped <= 0) return
      contextTrim.value = dropped
      if (!turn) trimmedAhead = true
    }
    catch {
      // A frame this page cannot read changes nothing on it.
    }
  }

  function handleStreamInitEvent(event: TurnFrame, eventId: string) {
    const trimmed = trimmedAhead
    trimmedAhead = false
    // The same turn replayed around a resync, which rebuilds the bubble from the frames after it.
    if (turn && eventId && turn.initId === eventId) return
    if (!trimmed) contextTrim.value = null
    // A turn whose terminal never reached this page: what its bubble holds is unknown, so its saved rows replace it.
    if (turn) {
      const stale = turn.bubble
      dropTurn()
      messages.value = messages.value.filter(m => m !== stale)
    }
    // A turn that saved no request, as a notice's woken turn, names instead the row its own rows come after (JF-1472).
    const anchor = typeof event.messageId === 'number' ? event.messageId : event.after
    const bubble: StreamingMessage = { _key: crypto.randomUUID(), role: 'assistant', content: '', createdAt: new Date().toISOString(),
      ...(typeof anchor === 'number' ? { _answers: anchor } : {}) }
    turn = { bubble, initId: eventId, turnId: typeof event.turn === 'number' ? event.turn : null, unsaved: new Map() }
    shownTurnId = turn.turnId
    inits++
    clearStreamBuffers()
    const startedAt = typeof event.startedAt === 'string' ? Date.parse(event.startedAt) : Number.NaN
    streamStartedAt.value = Number.isFinite(startedAt) ? startedAt : Date.now()
    streamingMessageKey.value = bubble._key!
    if (deps.liveChecklist) deps.liveChecklist.value = null
    deps.clearStoppable?.()
    messages.value.push(bubble)
    triggerRef(messages)
    streaming.value = true
    if (typeof event.thinkingMode === 'string' && event.thinkingMode) {
      streamStatus.value = `thinking (${event.thinkingMode})...`
    }
    followToBottom()
    void afterInit(bubble)
  }

  // The turn's user message, a drained one's included, is saved before its init: fetched first, so it shows before the
  // reply, and only then the queue read that drops its Queued row.
  async function afterInit(bubble: StreamingMessage) {
    const gen = viewGen
    if (sends.size) await Promise.allSettled(sends)
    if (gen !== viewGen || turn?.bubble !== bubble) return
    await mergeRows()
    if (gen !== viewGen || turn?.bubble !== bubble) return
    await readQueue({ init: true })
  }

  function handleStreamStatusEvent(m: StreamingMessage, event: { content?: string }) {
    const content = event.content
    if (content && (tryApplyToolProgress(m, content) || tryApplyUsageFromStatusContent(m, content)
      || tryApplyRouteFromStatusContent(m, content) || tryApplyContextFromStatusContent(m, content))) return
    // Sent just before the call runs, whereas its tool_call frame arrives only once it has finished —
    // too late to show a first-use download while it happens. Scoped to this turn, like the image bar.
    if (content === 'Using tool: browser') {
      browserSetupTurnKey.value = m._key ?? null
      startBrowserSetupPolling()
    }
    streamStatus.value = content ?? ''
  }

  function handleStreamReasoningEvent(m: StreamingMessage, event: { content: string }) {
    const stateChanged = markThinkingStartedIfFirst(m)
    streamReasoning.value += event.content
    // Property mutation on a shallowRef-held object does not trigger
    // reactivity. The streaming bubble reads streamReasoningHtml.value
    // (throttled markdown render below) instead of msg.reasoning, so
    // the user still sees the live update. msg.reasoning is kept in
    // sync so the post-stream renderMarkdown(msg.reasoning) path
    // displays the final text after the terminal triggerRef.
    m.reasoning = streamReasoning.value
    scheduleStreamReasoningRender()
    if (stateChanged) triggerRef(messages)
    if (!streamContent.value) {
      streamStatus.value = 'thinking...'
    }
    followToBottom()
  }

  function handleStreamTokenEvent(m: StreamingMessage, event: { content?: string, timestamp?: string }) {
    // Empty-content token events are emitted by OpenAI-compatible providers
    // (observed on Kimi K2.5 via OpenRouter) interleaved with every reasoning
    // chunk — the `content` field is always present in the API schema and
    // defaults to "" when the chunk only carries reasoning. Treating those as
    // a real reasoning→content transition was the "Thought for 0.01 seconds
    // during streaming" bug: the second empty-content token after the first
    // reasoning event was tripping the flip. Skip them entirely so the
    // transition fires only on the first byte of genuine content.
    if (!event.content) return
    const transitioned = finalizeThinkingOnTransition(m)
    streamStatus.value = ''
    if (event.timestamp) m.createdAt = event.timestamp
    if (turn?.callSinceText) {
      streamContent.value += roundBreak(streamContent.value, event.content)
      turn.callSinceText = false
    }
    streamContent.value += event.content
    m.content = streamContent.value
    scheduleStreamContentRender()
    // Trigger a single re-render at the reasoning→content transition so the
    // thinking card collapses and the content bubble appears. Subsequent
    // content tokens flow through streamContentHtml without touching the
    // messages-array reactivity, which is the whole point of the shallowRef
    // migration.
    if (transitioned) triggerRef(messages)
    followToBottom()
  }

  /** A turn joined late, or replayed after a resync, already shows its committed rounds' calls on their saved rows. */
  function shownOnSavedRow(bubble: Message, callId: string): boolean {
    return messages.value.some(r => savedRowOfTurn(bubble, r) && r.toolCalls?.some(tc => tc.id === callId))
  }

  /** A `{"toolStart":…}` or `{"toolEnd":…}` status: one call of the open round started or ended. True if consumed. */
  function tryApplyToolProgress(m: StreamingMessage, content: string): boolean {
    const starts = content.startsWith('{"toolStart"')
    if (!starts && !content.startsWith('{"toolEnd"')) return false
    let frame: ToolStart | ToolEnd | undefined
    try {
      const parsed = JSON.parse(content) as { toolStart?: ToolStart, toolEnd?: ToolEnd }
      frame = starts ? parsed.toolStart : parsed.toolEnd
    }
    catch {
      return true
    }
    // A blank id, as Ollama's native API gives every call, would merge a round's calls into one.
    if (typeof frame?.id !== 'string' || !frame.id) return true
    if (starts) callStarted(m, frame as ToolStart)
    else callEnded(m, frame as ToolEnd)
    return true
  }

  // Listed unfinished, with no result, so the bubble shows the round's calls while one of them waits on the operator.
  function callStarted(m: StreamingMessage, call: ToolStart) {
    if (!turn) return
    turn.callSinceText = true
    unfinishedCalls.value = [...unfinishedCalls.value, call.id]
    // A resync replays a saved round's frames, and its saved row shows the call already.
    if (shownOnSavedRow(m, call.id)) return
    if (!m.toolCalls) {
      m.toolCalls = []
      m.toolCallsCollapsed = false
    }
    const row: ToolCall = {
      id: call.id,
      name: call.name,
      icon: call.icon || 'wrench',
      arguments: call.arguments ?? '',
      resultText: null,
      resultStructured: null,
      _expanded: false,
      // Only the missing chevron shows it unfinished, so a screen reader is told.
      _running: true,
      _unsaved: true,
    }
    m.toolCalls.push(row)
    const rows = turn.unsaved.get(call.id)
    if (rows) rows.push(row)
    else turn.unsaved.set(call.id, [row])
    triggerRef(messages)
    followToBottom()
  }

  function callEnded(m: StreamingMessage, end: ToolEnd) {
    endCall(end.id)
    const shown = turn?.unsaved.get(end.id)?.findLast(tc => tc._running)
    if (!shown) return
    delete shown._running
    if (typeof end.resultText === 'string') {
      shown.resultText = end.resultText
      shown.resultStructured = end.resultStructured ?? null
      // The last call to end opens and the others close, as the round's tool_call frames did. One ending while another
      // still runs stays closed (M2), so a result does not push the call that waits on the operator out of view.
      if (!unfinishedCalls.value.length) {
        for (const tc of m.toolCalls ?? []) tc._expanded = false
        shown._expanded = true
      }
    }
    triggerRef(messages)
    followToBottom()
  }

  // The latest of the id's unfinished calls, as a call sharing its parent's id ends before its parent does.
  function endCall(id: unknown) {
    if (typeof id !== 'string' || !id) return
    const at = unfinishedCalls.value.lastIndexOf(id)
    if (at >= 0) unfinishedCalls.value = unfinishedCalls.value.toSpliced(at, 1)
  }

  /**
   * The row a call's start listed, now that its round is saved: the one of its id that has ended, else the latest. Null
   * when no start listed one, as for a call with no id, whose tool_call frame then lists it.
   */
  function takeStartedRow(id: unknown): ToolCall | null {
    const rows = typeof id === 'string' && id ? turn?.unsaved.get(id) : undefined
    if (!rows) return null
    const ended = rows.findIndex(tc => !tc._running)
    const [row] = rows.splice(ended >= 0 ? ended : rows.length - 1, 1)
    if (!rows.length) turn!.unsaved.delete(id as string)
    return row ?? null
  }

  // A call's tool_call frame comes once its round is saved, the round's frames together (JCLAW-170).
  function handleStreamToolCallEvent(m: StreamingMessage, event: ToolCallEvent) {
    if (turn) turn.callSinceText = true
    const started = takeStartedRow(event.id)
    // A call whose end came has left the unfinished calls already. A coding run's harness steps come as tool_call frames
    // with no id, while the round that started the run may still wait.
    if (!started || started._running) endCall(event.id)
    if (shownOnSavedRow(m, event.id)) return
    if (started) {
      // Listed since it started: the saved result replaces the one its end brought, and the row stays open or closed as
      // it is.
      delete started._running
      delete started._unsaved
      started.resultText = event.resultText ?? null
      started.resultStructured = event.resultStructured ?? null
    }
    else {
      appendUnlistedCall(m, event)
    }
    // JCLAW-683: scope the local image-gen progress bar to THIS turn. A
    // generate_image call is the only thing that runs the local sidecar's
    // step loop, so start polling now — keyed to the invoking assistant
    // message's _key — rather than on every streaming turn. This is what stops
    // a concurrent generation's load phase from leaking onto an unrelated turn.
    if (event.name === 'generate_image') {
      imageGenTurnKey.value = m._key ?? null
      startImageProgressPolling()
    }
    const checklist = checklistFromCall(event.name, event.arguments, event.resultText)
    if (checklist && deps.liveChecklist) deps.liveChecklist.value = checklist
    // JCLAW-228/562: the call produced inline attachments (image / voice clips) — attach them to the
    // streaming bubble so they render immediately (the server already persisted them on the
    // assistant turn).
    if (event.generatedAttachments?.length) {
      addGeneratedAttachments(m, event.generatedAttachments)
      startVideoPolling() // a generate_video placeholder (JCLAW-234) needs the progress poll to begin
    }
    triggerRef(messages)
    followToBottom()
  }

  function handleStreamCompleteEvent(m: StreamingMessage, event: { content?: string }) {
    // Reasoning-only turn (no content streamed): finalize duration here.
    finalizeThinkingOnTransition(m)
    m.content = event.content || streamContent.value
    // Collapsing thinking + swapping in final content shifts layout height.
    // Re-pin to the bottom so the next thing the user sees is fully in view.
    followToBottom()
  }

  function handleStreamStoppedEvent(m: StreamingMessage) {
    // Keep what already streamed and mark it, rather than replacing the bubble with an error.
    const existing = m.content || streamContent.value || ''
    m.content = existing ? existing.trimEnd() + '\n\n_(stopped)_' : '_(stopped before any response)_'
    m._stopped = true
  }

  /** End the open turn: the bubble keeps its final text, and the saved rows, its reply committed first, are merged. */
  function endTurn() {
    if (!turn) return
    summarizedSinceReply.value = false
    finalizeThinkingOnTransition(turn.bubble)
    dropUnsavedCalls(turn)
    dropTurn()
    flushStreamRender()
    triggerRef(messages) // re-render with final content + markdown
    // triggerRef can add height (markdown codeblocks expand, metrics pill
    // appears if usage arrived after complete). Wait a tick so the DOM
    // reflects the final layout, then pin to the bottom.
    void nextTick().then(followToBottom)
    void refreshConversations()
    // Re-sync agents too: the agent can rewrite its own model mid-turn via
    // the jclaw_api tool (PUT /api/agents/{id} → Agent.modelProvider/modelId).
    // The header selector reads selectedAgent through effectiveModel, so
    // without this it stays pinned to the pre-switch model until a manual
    // reload. The tool's PUT commits in its own Tx mid-turn, well before the
    // terminal frame, so the new value is already persisted by now.
    void refreshAgents()
    // Every engine commits the reply before it publishes the terminal frame, so the bubble pairs with it now. The saved
    // rows can render taller than the bubble, with no frame after them, so a reader at the bottom follows them (JF-229).
    void mergeRows().then(() => nextTick(followToBottom))
  }

  /**
   * On open, and after a resync: if no turn runs, the saved rows are final, which covers a turn that ended before the
   * page subscribed or while the stream was away; a turn still open here then ended unseen, and its rows replace it.
   */
  async function settleIfIdle() {
    const at = inits
    const gen = viewGen
    const status = await readQueue()
    if (!status || status.busy || gen !== viewGen || at !== inits) return
    dropUnseenTurn()
    await mergeRows()
  }

  /** The calls of a round the turn ended before saving, which a reload of the turn does not show either. */
  function dropUnsavedCalls(ended: OpenTurn) {
    const unsaved = new Set([...ended.unsaved.values()].flat())
    ended.unsaved.clear()
    const calls = ended.bubble.toolCalls
    if (unsaved.size && calls) ended.bubble.toolCalls = calls.filter(tc => !unsaved.has(tc))
  }

  /** The open turn ended where this page could not see it: what its bubble holds is unknown, so its saved rows replace it. */
  function dropUnseenTurn() {
    const ended = turn
    if (!ended) return
    dropTurn()
    clearStreamBuffers()
    messages.value = messages.value.filter(m => m !== ended.bubble)
    triggerRef(messages)
  }

  // The stream will not reopen by itself: what was saved and queued shows until the page reopens it.
  function giveUpTurn() {
    dropUnseenTurn()
    void mergeRows()
    void readQueue()
  }

  /** Frames the page cannot have are gone: reload the rows and rebuild the turn from the frames after this one. */
  function handleResync() {
    const open = turn
    if (open) {
      clearBubble(open.bubble)
      open.unsaved.clear()
      clearStreamBuffers()
      triggerRef(messages)
    }
    const gen = viewGen
    void (async () => {
      await mergeRows({ full: true })
      if (gen === viewGen) await settleIfIdle()
    })()
  }

  /** Applies a status frame whose content belongs to no bubble's text; false for one the bubble shows. */
  function applyStatusCue(content: string): boolean {
    // A compaction runs in the turn's prologue, ahead of its init, so its frames belong to no bubble.
    if (content.startsWith('{"compaction"')) {
      applyCompactionFrame(content)
      return true
    }
    // A request steered into the turn is saved between its tool rows and its reply (JF-205): read it now, so it shows
    // above the reply still streaming, in every tab watching the turn.
    if (content.startsWith('{"steered"')) {
      const open = turn
      const savedText = streamContent.value.length
      void mergeRows().then(() => {
        if (open && turn === open) dropTextSavedRowsShow(open.bubble, savedText)
      })
      return true
    }
    // A trim comes from the prologue too, or from a resend mid-turn, and shows by the composer, not in the bubble.
    if (content.startsWith('{"contextTrim"')) {
      applyTrimFrame(content)
      return true
    }
    return false
  }

  function dispatchFrame(event: TurnFrame, eventId: string) {
    if (event.type === 'init') {
      handleStreamInitEvent(event, eventId)
      return
    }
    if (event.type === 'resync') {
      handleResync()
      return
    }
    // Cues: the server changed what no turn's frames carry (JF-208). Rows saved while a turn runs are read at its end,
    // so its rounds never refetch rows the page shows.
    if (event.type === 'queue') {
      void readQueue()
      return
    }
    if (event.type === 'rows') {
      if (!turn) mergeOnRowsCue()
      return
    }
    // The list as stored once the reply's finished items were closed after the turn ended (JF-974).
    if (event.type === 'checklist') {
      const items = checklistFromCue(event.items)
      if (items && deps.liveChecklist) deps.liveChecklist.value = items
      return
    }
    if (event.type === 'status' && typeof event.content === 'string' && applyStatusCue(event.content)) return
    const m = turn?.bubble
    if (!m) return
    switch (event.type) {
      case 'status':
        handleStreamStatusEvent(m, event as { content?: string })
        break
      case 'reasoning':
        handleStreamReasoningEvent(m, event as { content: string })
        break
      case 'token':
        handleStreamTokenEvent(m, event as { content?: string, timestamp?: string })
        break
      case 'tool_call':
        handleStreamToolCallEvent(m, event as unknown as ToolCallEvent)
        break
      case 'complete':
        handleStreamCompleteEvent(m, event as { content?: string })
        endTurn()
        break
      case 'error':
        handleStreamErrorEvent(m, event as { content?: unknown })
        endTurn()
        break
      case 'stopped':
        handleStreamStoppedEvent(m)
        endTurn()
        break
    }
  }

  /**
   * Follow the conversation a send just named, which the page shows from now on; `ownRows` when the rows shown are its
   * own, not the last conversation's left up by a load that has not landed or failed.
   */
  function follow(conversationId: number, ownRows: boolean) {
    selectedConvoId.value = conversationId
    followedConvoId.value = conversationId
    if (ownRows && deps.rowsConvoId) deps.rowsConvoId.value = conversationId
  }

  /**
   * The answer to a send: the turn renders from the stream, so this only places what the stream never carries. The
   * view follows the answer's conversation, which a new chat or a load that never opened the stream had not, and a
   * stream that gave up there opens again.
   */
  async function applyAnswer(answer: TurnAnswer, sent: Message, sentConversationId: number | null,
    uploaded: UploadedAttachment[]) {
    if (answer.status === 'command') {
      await applyCommandAnswer(answer, sent, sentConversationId)
      return
    }
    if (answer.conversationId != null && followedConvoId.value !== answer.conversationId) {
      follow(answer.conversationId, sentConversationId === null)
    }
    else stream.reopen()
    if (answer.status === 'queued') {
      messages.value = messages.value.filter(m => m !== sent)
      triggerRef(messages)
      showQueued({
        text: sent.content ?? '',
        attachmentNames: uploaded.map(u => u.originalFilename || u.kind),
        position: answer.position ?? 1,
      })
      void readQueue()
    }
  }

  async function applyCommandAnswer(answer: TurnAnswer, sent: Message, sentConversationId: number | null) {
    // The server answers a slash command without saving its text.
    sent._local = true
    const reply: Message = { _key: crypto.randomUUID(), role: 'assistant', content: answer.content ?? '',
      createdAt: new Date().toISOString(), _local: true }
    const elsewhere = answer.conversationId != null && answer.conversationId !== sentConversationId
    if (elsewhere && openConversation) {
      // /new made a conversation (JCLAW-26): shown as a load shows it, with a reply that was not saved after its rows.
      const id = answer.conversationId!
      const shownBefore = new Set(messages.value)
      try {
        await openConversation(id)
      }
      catch (e) {
        console.error('Failed to open the conversation a command ran in:', e)
        if (selectedConvoId.value !== id) return
        // The command ran; only showing its conversation failed. The rows shown before the load are not that
        // conversation's, so they go: the message shows with its reply, then why, then the rows the operator added since,
        // and the conversation's stream and saved rows come as after a load. A saved reply pairs with its row, so it
        // shows though no read of them succeeds, and never twice.
        const failed: Message = { _key: crypto.randomUUID(), role: 'assistant', content: 'Error: ' + apiErrorDetails(e).message,
          createdAt: new Date().toISOString(), _local: true }
        if (answer.saved) delete reply._local
        messages.value = [sent, reply, failed, ...messages.value.filter(m => m !== sent && !shownBefore.has(m))]
        triggerRef(messages)
        follow(id, true)
        if (answer.saved) await mergeRows()
        return
      }
      // The operator opened another conversation while this one loaded.
      if (selectedConvoId.value !== id) return
      if (!answer.saved) {
        messages.value = [...messages.value, sent, reply]
        triggerRef(messages)
      }
      void nextTick().then(scrollToBottom)
      return
    }
    if (elsewhere) follow(answer.conversationId!, sentConversationId === null)
    if (answer.pick) deps.applyPick?.(answer.pick)
    if (answer.saved) {
      // The reply committed before the answer: the merge puts it where the server did.
      await mergeRows()
    }
    else {
      messages.value = [...messages.value, reply]
      triggerRef(messages)
    }
    void nextTick().then(scrollToBottom)
    // A /stop typed here ended the open turn, whose stopped frame may never arrive: an idle read ends it on the page.
    if (turn) await settleIfIdle()
  }

  /** The agent a message goes out as, or null where none can be sent. */
  function sendingAgent(): number | null {
    // Subagent transcripts are read-only — the user reached this view via a
    // "View transcript" link, and there's no well-defined target agent to
    // post to (the dropdown shows a top-level agent, not the subagent).
    // While a link looks for its chat, a message would start another one: it stays in the box.
    return subagentTranscript.value || deps.openingId?.value != null ? null : selectedAgentId.value
  }

  function emptyTextBox() {
    input.value = ''
    if (chatInput.value) chatInput.value.style.height = 'auto'
  }

  async function sendMessage() {
    // The message goes out as the agent it was typed under.
    const agentId = sendingAgent()
    if (!agentId) return
    const text = input.value.trim()
    const files = attachedFiles.value.slice()
    if (!text && !files.length) return
    // A side question or side conversation never enters this conversation, so the box gives up its text only:
    // attachments and a quote wait for the next message.
    if (deps.askSide?.(text)) {
      emptyTextBox()
      focusInput()
      return
    }
    const quote = deps.quote?.value ?? null
    // The box gives up what it sends before the upload, so an Enter during the upload finds only what was typed since.
    emptyTextBox()
    if (deps.quote) deps.quote.value = null
    attachedFiles.value = []
    await send(agentId, text, quote, files)
  }

  async function resendMessage(text: string, files: File[]) {
    const agentId = sendingAgent()
    if (agentId) await send(agentId, text.trim(), null, files)
  }

  /**
   * Sends one message to the conversation in view. JCLAW-25: {@code text} is the user's raw text. Attachment metadata
   * rides in the `attachments` field; the backend persists chat_message_attachment rows and synthesizes the LLM content
   * parts (image_url for images, bracketed file references for non-images) from those rows on every turn.
   */
  async function send(agentId: number, text: string, quote: ChatQuote | null, pending: File[]) {
    // The turn shown as the operator typed: the uploads and a stop in flight can outlast it.
    const stopTurn = STOP_COMMAND.test(text) ? shownTurnId : null

    // The message shows in the chat at once rather than nowhere while its files upload.
    attachError.value = null
    queueFull.value = false
    const sent: Message = { _key: crypto.randomUUID(), role: 'user', content: text, createdAt: new Date().toISOString(), ...(quote ? { _quote: quote } : {}), _sending: true }
    messages.value.push(sent)
    triggerRef(messages)
    scrollToBottom()
    focusInput()
    // It goes to the conversation it was typed in, or its New Chat's, wherever the view is once its files upload.
    let sentConversationId = selectedConvoId.value
    const chat = sentConversationId === null ? newChat : null
    let gen = viewGen
    const uploadAhead = lastUpload
    let release!: () => void
    lastUpload = new Promise<void>((resolve) => {
      release = resolve
    })
    let uploaded: UploadedAttachment[]
    try {
      const handles = await uploadOrReportAttachError(agentId, pending)
      if (handles === null) {
        // A quote stays in the view it was taken in (JF-784): one the operator has left gets back its words alone.
        takeBack(sent, text, gen === viewGen ? quote : null, pending)
        return
      }
      uploaded = handles
      await uploadAhead
    }
    finally {
      release()
    }
    // Map the just-uploaded attachments onto the optimistic user bubble so
    // the file chips render immediately. Without this, the chips stayed
    // hidden until the next /messages refetch surfaced the persisted
    // {@link MessageAttachment} rows — observable as "I uploaded a file
    // but it doesn't show until I leave and come back."
    sent.attachments = buildOptimisticAttachments(uploaded)
    if (sent.attachments) triggerRef(messages)
    if (pendingStop) await pendingStop

    // The message goes with the picks held then or made by a command ahead.
    let overrides = deps.pendingOverrides?.value ?? {}
    // A New Chat creates its conversation with its first message; one sent before that has settled goes there too.
    const waited = chat?.latest != null
    if (chat && !waited && chat.created !== null) {
      // The chat's first message was answered while this one waited to post.
      sentConversationId = chat.created
      if (selectedConvoId.value === sentConversationId) gen = viewGen
    }
    for (let ahead = chat?.latest ?? null; chat && ahead;) {
      sentConversationId = await ahead
      // An answer following its conversation moved the view there; leaving the chat did not.
      if (!chat.left || (sentConversationId !== null && selectedConvoId.value === sentConversationId)) gen = viewGen
      // A command makes no conversation: the send that went out after it may.
      ahead = sentConversationId === null && chat.latest !== ahead ? chat.latest : null
    }
    // No send ahead made a conversation, so this one does, with the picks held now: a /model or /think ahead may have
    // changed them.
    if (waited && gen === viewGen && sentConversationId === null) overrides = deps.pendingOverrides?.value ?? {}
    // A load started while the message waited, by an answer ahead or during its upload, replaced the rows it showed in.
    if (gen === viewGen && selectedConvoId.value === sentConversationId && !messages.value.includes(sent)) {
      messages.value = [...messages.value, sent]
      triggerRef(messages)
    }
    // A /compact answers only when it is done, so its card opens here; the bus or the answer ends it.
    const compacting = COMPACT_COMMAND.test(text)
    if (compacting) {
      // No saved row will ever pair with a command's text, so a merge before the answer leaves it where it was sent.
      sent._local = true
      setCompaction({ phase: 'start', tokensBefore: null })
    }
    const post = useApiMutation()
    const request = post.mutate<TurnAnswer>('/api/chat/turn', {
      method: 'POST',
      body: {
        agentId,
        conversationId: sentConversationId,
        message: text,
        attachments: uploaded,
        ...(quote ? { quote } : {}),
        ...(stopTurn != null ? { stopTurn } : {}),
        ...(sentConversationId == null ? overrides : {}),
      },
    })
    sends.add(request)
    const pendingCompact: CompactSend | null = compacting
      ? { conversationId: sentConversationId, sent, request, ended: false }
      : null
    if (pendingCompact) compactSend = pendingCompact
    let settle: (conversationId: number | null) => void = () => {}
    const created = chat && sentConversationId === null
      ? new Promise<number | null>((resolve) => {
          settle = resolve
        })
      : null
    if (chat && created) chat.latest = created
    let answer: TurnAnswer | null = null
    // A send the full line refused gets its files back with their previews.
    let filesBack = false
    try {
      try {
        answer = await request
      }
      finally {
        sends.delete(request)
        delete sent._sending
        if (compactSend === pendingCompact) compactSend = null
        if (pendingCompact && !pendingCompact.ended) setCompaction(null)
      }
      if (pendingCompact && !pendingCompact.ended && answer?.compaction) {
        setCompaction({ phase: 'done', ...answer.compaction, tokensBefore: answer.compaction.tokensBefore })
      }
      void refreshConversations()
      // A row the last merge held back for a send not yet answered shows now, whatever the answer.
      if (deps.holdingRows?.()) void mergeRows()
      // The operator left the view the message was sent from; the turn runs on and shows wherever its conversation opens.
      if (gen !== viewGen || selectedConvoId.value !== sentConversationId) return
      if (!answer) {
        // The bus already showed how the command ended, and its reply arrives as a saved row: the lost request is no error.
        if (pendingCompact?.ended) return
        if (post.errorDetails.value?.code === 'queue_full') {
          giveBack(sent, text, quote, pending)
          filesBack = true
          return
        }
        sent._local = true
        const refused: Message = { _key: crypto.randomUUID(), role: 'assistant', content: 'Error: ' + (post.error.value || 'Failed to get response'), createdAt: new Date().toISOString(), _local: true }
        messages.value = [...messages.value, refused]
        triggerRef(messages)
        return
      }
      await applyAnswer(answer, sent, sentConversationId, uploaded)
    }
    finally {
      if (!filesBack) revokeAttachmentPreviews(pending)
      if (chat && created) {
        if (chat.latest === created) chat.latest = null
        if (answer?.conversationId != null) chat.created = answer.conversationId
        settle(answer?.conversationId ?? null)
      }
    }
  }

  /**
   * A full line refuses a Chat send outright rather than dropping a waiting one (D6), so nothing of it stays in the
   * chat, and the box gets back what was sent, ahead of anything typed since, to send once there is room (M1-75).
   */
  function giveBack(sent: Message, text: string, quote: ChatQuote | null, files: File[]) {
    takeBack(sent, text, quote, files)
    queueFull.value = true
  }

  /** Takes a message that did not go out off the chat and puts it back in the box, ahead of anything typed since. */
  function takeBack(sent: Message, text: string, quote: ChatQuote | null, files: File[]) {
    messages.value = messages.value.filter(m => m !== sent)
    triggerRef(messages)
    input.value = [text, input.value].filter(Boolean).join('\n')
    if (deps.quote && quote && !deps.quote.value) deps.quote.value = quote
    attachedFiles.value = [...files, ...attachedFiles.value]
  }

  onUnmounted(() => {
    closeView()
    if (compactionTimer) clearTimeout(compactionTimer)
  })

  return {
    streamContent,
    streamStatus,
    unfinishedCalls,
    compaction,
    summarizedSinceReply,
    compactedTick,
    contextTrim,
    queueFull,
    streamingMessageKey,
    streamContentHtml,
    streamReasoningHtml,
    streamStartedAt,
    sendMessage,
    resendMessage,
    stopStreaming,
    leaveView,
  }
}
