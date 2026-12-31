<script setup lang="ts">
import {
  ArrowDownTrayIcon,
  ArrowUturnLeftIcon,
  BoltIcon,
  EyeIcon,
  EyeSlashIcon,
  FilmIcon,
  LightBulbIcon,
  MicrophoneIcon,
  PaperAirplaneIcon,
  PaperClipIcon,
  PencilSquareIcon,
  SpeakerWaveIcon,
  SpeakerXMarkIcon,
  VideoCameraSlashIcon,
  XMarkIcon,
} from '@heroicons/vue/24/outline'
// Solid lightbulb for the active-reasoning header — the outline bulb on the
// composer's Think toggle means "thinking available", the solid+amber bulb
// on an expanded reasoning block means "thoughts are here, shining." Solid
// stop icon is the filled red square used to interrupt an in-flight stream.
// Solid microphone pairs with the outline icon to signal "recording live."
import {
  LightBulbIcon as LightBulbIconSolid,
  MicrophoneIcon as MicrophoneIconSolid,
  StopIcon as StopIconSolid,
} from '@heroicons/vue/24/solid'
import { formatSize } from '~/utils/format'
// Filter out tool messages and empty assistant messages (tool call records) from display.
// The predicate lives in ~/utils/display-message-filter for unit-testability; see
// JCLAW-75 for the specific reasoning-stream regression the reasoning-aware
// suppression rule closes.
import { shouldDisplayMessage } from '~/utils/display-message-filter'
import { messageRenderToken } from '~/utils/message-reconcile'
import { fetchMessagesAfter } from '~/utils/conversation-messages'

import type { Agent, AgentSkill, AgentTool, ChatQuote, ChecklistItem, Conversation, Message, ConfigResponse, Prompt, SlashCommand } from '~/types/api'
import { useChatComposer } from '~/composables/useChatComposer'
import { useChatMessageActions } from '~/composables/useChatMessageActions'
import { meterWindow, useChatUsageMeter } from '~/composables/useChatUsageMeter'
import { useChatAttachments } from '~/composables/useChatAttachments'
import { useChatScroll } from '~/composables/useChatScroll'
import { useChatConversation, type ChatConversationLoadHooks } from '~/composables/useChatConversation'
import { useAgentModel } from '~/composables/useAgentModel'
import { useChatSavedRows } from '~/composables/useChatSavedRows'
import { useChatQueue, type QueuedMessageView } from '~/composables/useChatQueue'
import { mcpAppHostKey } from '~/composables/useMcpAppBridge'
import { useChatSubagents } from '~/composables/useChatSubagents'
import { openCounts, useChatBackgroundWork } from '~/composables/useChatBackgroundWork'
import { useMediaGenPolling } from '~/composables/useMediaGenPolling'
import { useChatStream } from '~/composables/useChatStream'
import { useConversationSummaries } from '~/composables/useConversationSummaries'
import { BEFORE_FIRST_MESSAGE, placeSummaryMarkers, type SummaryMarker } from '~/utils/summary-markers'
import { useChatReplyHandoff } from '~/composables/useChatReplyHandoff'
import { QUOTE_KIND_LABELS, quoteFor, splitQuotedReply } from '~/utils/quoted-reply'
import { requestLabels, wordsOf } from '~/utils/steered-message'
import { includedOf } from '~/utils/included-answer'
import { useStreamProgress } from '~/composables/useStreamProgress'
import { findProviderModel, isLocalProvider, modelSupportsTools } from '~/composables/useProviders'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import ChatSummaryDivider from '~/components/chat/ChatSummaryDivider.vue'
import ChatTrimNotice from '~/components/chat/ChatTrimNotice.vue'
import ChatQueueFullNotice from '~/components/chat/ChatQueueFullNotice.vue'
import ChatQueuedBubble from '~/components/chat/ChatQueuedBubble.vue'
import ChatBrowserSetupBar from '~/components/chat/ChatBrowserSetupBar.vue'
import ChatAgentSelector from '~/components/chat/ChatAgentSelector.vue'
import ChatChecklistSection from '~/components/chat/panels/ChatChecklistSection.vue'
import type { WithheldSkill } from '~/components/chat/ChatWithheldSkillsNotice.vue'
import McpElicitationForm from '~/components/chat/McpElicitationForm.vue'
import SelfEditApprovalPrompt from '~/components/chat/SelfEditApprovalPrompt.vue'
import ScrollJumpButton, { SCROLL_JUMP_CLEARANCE } from '~/components/ScrollJumpButton.vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import ChatShellToggle from '~/components/chat/shell/ChatShellToggle.vue'
import ChatRail from '~/components/chat/shell/ChatRail.vue'
import ChatOutline from '~/components/chat/outline/ChatOutline.vue'
import ChatOutlineSlim from '~/components/chat/outline/ChatOutlineSlim.vue'
import { useChatOutline } from '~/composables/useChatOutline'
import ChatBtwSection from '~/components/chat/panels/ChatBtwSection.vue'
import { useChatBtw } from '~/composables/useChatBtw'
import ChatBackgroundSection from '~/components/chat/background/ChatBackgroundSection.vue'
import ChatQueueSection from '~/components/chat/queue/ChatQueueSection.vue'
import ChatQueueSideList from '~/components/chat/queue/ChatQueueSideList.vue'
import ChatSideStartDivider from '~/components/chat/ChatSideStartDivider.vue'
import { useChatSides } from '~/composables/useChatSides'
import ChatQueueChannelSection from '~/components/chat/queue/ChatQueueChannelSection.vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import { displayWords, firstWords, includedSubject, queuedStatus, runPlaces, useChatQueueActions } from '~/composables/useChatQueueActions'
import { isChannelQueue, ownQueuedLabel } from '~/utils/channel-queue'
import { provideChatShell } from '~/composables/useChatShell'
import { useChatChecklist } from '~/composables/useChatChecklist'
import { useMcpElicitations } from '~/composables/useMcpElicitations'
import { useJclawEdits, type LiveSelfEditRecord } from '~/composables/useJclawEdits'
import { useQuestionDock } from '~/composables/useQuestionDock'
import { useDockFit } from '~/composables/useDockFit'
import { timeOfDay, groupSelfEditRecords, recordMeta, SELF_EDIT_KIND, selfEditDockKey } from '~/utils/self-edit'
import { syncVisualEnabled } from '~/utils/visual/spec'

// Before the first await, so the page's own composables can report to the side-panel frame its template mounts.
const chatShell = provideChatShell()

// Issued before either await so the two round trips overlap — in an SPA Nuxt
// starts a useFetch at its call site, not at the await.
const agentsFetch = useFetch<Agent[]>('/api/agents')
const configFetch = useFetch<ConfigResponse>('/api/config')
const { data: agents, refresh: refreshAgents } = await agentsFetch
const { data: configData } = await configFetch
watch(configData, syncVisualEnabled, { immediate: true })

// Seed selectedAgentId synchronously from the agents we just loaded so the
// conversations useFetch below has a valid agentId on its first render. If we
// leave this null, useFetch evaluates the URL function to a string containing
// "agentId=null" — harmless — but more importantly: an earlier version of this
// page passed null as the URL itself, which Nuxt stringified to fetch `/null`,
// got Nitro's SPA-fallback HTML back with a 200, and crashed downstream
// consumers expecting an array. The auto-select watcher below still runs so
// later agent reloads (e.g. refreshAgents) keep working.
const selectedAgentId = ref<number | null>(
  agents.value?.find(a => a.isMain)?.id ?? agents.value?.[0]?.id ?? null,
)

// JCLAW-791: real-time voice mode overlay — a live spoken conversation with the
// current agent. Distinct from the composer's "Record voice" button (which just
// attaches an audio clip).
const voiceModeActive = ref(false)

// Extract configured providers and their models from config
const configDataRef = computed(() => configData.value ?? null)
const { providers } = useProviders(configDataRef)

/** Broken images inside a rendered markdown body collapse instead of showing
 *  the browser's broken-image icon + alt text. Markdown is injected via v-html
 *  (no Vue `@error` binding possible), so we delegate. The usual culprit: a
 *  model re-embeds a generated image with a markdown `![]()` whose URL it
 *  invented — the real image already renders as the attachment card above, so
 *  hiding the dead embed leaves a clean reply. Scoped to `.prose-chat` so the
 *  generated-image card (a separate template, not v-html) and favicons are
 *  untouched. Must run in the capture phase — `error` events don't bubble. */
function onMarkdownImageError(ev: Event) {
  const target = ev.target as HTMLElement | null
  if (target instanceof HTMLImageElement && target.closest('.prose-chat')) {
    target.style.display = 'none'
  }
}

// Function form (not a Ref) so Vue's reactivity tracks `selectedAgentId.value`
// on every URL evaluation — useFetch refetches automatically when the user
// picks a different agent. selectedAgentId is seeded synchronously above, so
// the URL is well-formed on first render. (NEVER pass a value-may-be-null
// Ref/function to useFetch: it stringifies null to "null" and fetches `/null`,
// Nitro's SPA fallback returns 200 + the index HTML, and downstream consumers
// crash trying to treat HTML as a Conversation[].)
const { data: conversations, refresh: refreshConversations } = await useFetch<Conversation[]>(
  () => `/api/conversations?channel=web&agentId=${selectedAgentId.value}&limit=50`,
)
// Conversation lifecycle (current-conversation messages, load/switch/resolve,
// end-of-stream id reconciliation, read-only subagent transcript) lives in
// useChatConversation, which OWNS the messages shallowRef every other chat
// composable reads (shallowRef so per-token property mutations don't cascade
// through computeds that walk the array; structural changes triggerRef it). Its
// loadConversation side effects (video poll, subagent-collapse, scroll, focus)
// are wired through convHooks *after* the leaf composables below are created —
// they read this composable's messages, so it must exist first. See the wiring
// block after useChatSubagents.
const convHooks: ChatConversationLoadHooks = {}
// The conversation whose turn stream useChatStream follows: set once its rows have loaded, cleared before the next load.
const followedConvoId = ref<number | null>(null)
// JF-784: the conversation the shown rows are of, which a quote taken from them names. A load leaves the last
// conversation's rows up until its own land, and a failed one leaves them for good, while a send there still follows it.
const rowsConvoId = ref<number | null>(null)
// Whether that stream is up, which useChatStream keeps; the queue read's hold rule needs it.
const conversationStreamUp = ref(false)
// Whether that stream is still replaying the running turn's past, which useChatStream also keeps; the checklist reads it.
const conversationStreamReplaying = ref(false)
const {
  messages,
  selectedConvoId,
  subagentTranscript,
  effectiveDisplayAgentId,
  clearSubagentTranscript,
  initializing,
  resolveAndLoadConversation,
  loadConversation,
  hasOlderMessages,
  loadingOlder,
  earlierUsages,
  loadOlderMessages,
} = useChatConversation({ agents, selectedAgentId, hooks: convHooks })

// Deep-link: if ?conversation=ID is present, load that conversation and switch
// to its agent on mount.
const route = useRoute()
const router = useRouter()
const deepLinkConvoId = route.query.conversation ? Number(route.query.conversation) : null
const linkedConvoId = ref(deepLinkConvoId || null)
// The chat a link has yet to find. It counts as open: the start screen, painted first, jumped to the chat's layout.
const openingId = computed(() => (selectedConvoId.value === null ? linkedConvoId.value : null))

// Agent + model + thinking-config state (model resolution chain, capability
// pills, the teleported thinking-level menu, and the agent/conversation-override
// writes) lives in useAgentModel. Placed after useChatConversation because its
// effectiveModel resolver reads selectedConvoId + the conversations list;
// selectedAgentId stays a page ref (cross-coupled + template v-model).
const {
  selectedAgent,
  currentConversation,
  resolvedModel,
  selectedModelInfo,
  selectedModelKey,
  thinkingSupported,
  thinkingLock,
  thinkingLevels,
  thinkingActive,
  thinkingPillInert,
  thinkingPillTitle,
  visionSupported,
  audioSupported,
  videoSupported,
  visionSwitchedOff,
  audioSwitchedOff,
  videoSwitchedOff,
  thinkingMenuOpen,
  thinkPillRef,
  thinkingMenuStyle,
  toggleThinkingPill,
  openThinkingMenu,
  scheduleCloseThinkingMenu,
  setThinkingLevel,
  onModelKeyChange,
  currentThinkingLevel,
  pendingOverrides,
  applyPick,
  overrideError,
} = useAgentModel({
  agents,
  selectedAgentId,
  selectedConvoId,
  conversations,
  providers,
  messages,
  refreshConversations,
})
// JF-1168: a service agent has no owner, so it takes no /btw or /side, and its side threads and side conversations
// are read-only. The page leaves both commands to the server, which says so.
const serviceAgent = computed(() => selectedAgent.value?.serviceAgent === true)
const SERVICE_AGENT_SIDES = 'this is a service agent, so its side conversations are read-only'
const input = ref('')
// JCLAW-1299: the message the next send replies to, shown above the composer until sent or dismissed.
const pendingQuote = ref<ChatQuote | null>(null)
// JF-784: a quote stays in the chat it was taken from, where its text already is; another chat would read it as its own.
// So the operator's every move drops it: another agent here, a conversation opening in beforeLoad, and New Chat. A new
// chat's view following the conversation its first send created is no move.
watch(selectedAgentId, () => {
  pendingQuote.value = null
})
// JCLAW-1569: the stream's latest checklist call, or the list a `checklist` cue carries once the turn has ended;
// otherwise the stored row, which /reset and abandonment clear.
const liveChecklist = ref<ChecklistItem[] | null>(null)
watch(selectedConvoId, () => {
  liveChecklist.value = null
})
// `streaming` and `streamReasoning` (below) are page-level shared refs, not
// owned by useChatStream: useChatScroll pins the reasoning body off them,
// useMediaGenPolling tears down on streaming-end, and displayMessages /
// isEmptyChat / the template read `streaming` — all constructed before the
// stream composable. Keeping them here dissolves that construction cycle.
// True while the conversation stream has a turn open, whichever started it.
const streaming = ref(false)
const chatInput = ref<HTMLTextAreaElement | null>(null)

// streamReasoning is a page-level shared ref (see note above the `streaming`
// declaration): useChatScroll pins the reasoning body off it, and useChatStream
// mutates it as reasoning tokens arrive.
const streamReasoning = ref('')
// Autoscroll coordination (viewport el + scrollToBottom + reasoning-body pin)
// lives in useChatScroll; it reads the stream state it reacts to as args.
const { messagesEl, scrollToBottom, keepViewport, appendFollowing, followToBottom, scrolledAway, revealAt } = useChatScroll(streaming, streamReasoning, loadOlderMessages)

// A press never focuses the button (mousedown.prevent), so a reader typing keeps their caret. A keyboard user who
// pressed it moves to the message box, where a reader at the newest message types next, as the button unmounts:
// the list would hand their next Tab to Load earlier messages, at the top.
function jumpToLatest(e: MouseEvent) {
  if (document.activeElement === e.currentTarget) focusInput()
  scrollToBottom()
}

// Older turns without scrolling, for a keyboard or screen-reader user; focus moves to the list once none remain.
const loadOlderButton = ref<HTMLButtonElement | null>(null)
async function loadEarlierMessages() {
  if (loadingOlder.value) return
  const hadFocus = document.activeElement === loadOlderButton.value
  await loadOlderMessages(keepViewport)
  if (hadFocus && !hasOlderMessages.value) messagesEl.value?.focus()
}

onMounted(() => {
  focusInput()
})

// Media-generation progress pollers (video job status + local image-gen
// step-percent) live in useMediaGenPolling. Both straddle the stream and
// conversation lifecycles: the page sets imageGenTurnKey and calls the start*
// controls from its stream/conversation handlers below.
const {
  videoJobStatus,
  imageGenPercent,
  imageGenTurnKey,
  startVideoPolling,
  stopVideoPolling,
  startImageProgressPolling,
} = useMediaGenPolling(messages, streaming)

// The browser tool's first-use download (driver Node.js + Chromium), shown on the turn whose
// browser call is waiting on it. The grace covers the gap between the "Using tool: browser"
// status and the backend marking the setup in flight.
const { status: browserSetup, start: startBrowserSetup, stop: stopBrowserSetupPolling } = useBrowserSetupPolling()
const browserSetupTurnKey = ref<string | null>(null)
function startBrowserSetupPolling() {
  startBrowserSetup(5000)
}
watch(streaming, (on) => {
  if (!on) {
    stopBrowserSetupPolling()
    browserSetupTurnKey.value = null
  }
})

onMounted(() => {
  // Capture phase: image load errors don't bubble, so a document-level listener
  // only sees them in capture. The handler is scoped to `.prose-chat`.
  document.addEventListener('error', onMarkdownImageError, true)
})

onUnmounted(() => {
  document.removeEventListener('error', onMarkdownImageError, true)
})

const { requests: jclawEdits, liveRecords: liveSelfEditRecords, remove: dropJclawEdit } = useJclawEdits(
  selectedConvoId,
  () => refetchPendingSelfEditRecords(),
)

// A self-edit record's bus event is newer than the row the page loaded, and one written mid-turn has no row yet: it
// shows at once and gives way to the saved row when a merge brings it.
function withLiveSelfEditRecords(rows: Message[]): Message[] {
  const live = liveSelfEditRecords.value
  if (!live.size) return rows
  const shown = new Set<number>()
  const out = rows.map((m) => {
    const update = m.id != null && m.messageKind === SELF_EDIT_KIND ? live.get(m.id) : undefined
    if (m.id != null) shown.add(m.id)
    return update ? { ...m, metadata: update.metadata } : m
  })
  for (const { recordId, metadata } of live.values()) {
    if (shown.has(recordId)) continue
    out.push({
      id: recordId,
      _key: `self-edit-${recordId}`,
      // As the saved row reads, so nothing that reads roles takes it for a reply.
      role: 'system' as Message['role'],
      content: null,
      messageKind: SELF_EDIT_KIND,
      metadata,
      createdAt: metadata.raisedAt ?? new Date().toISOString(),
    })
  }
  return out
}

const shownRows = computed(() => withLiveSelfEditRecords(
  messages.value.filter(m => shouldDisplayMessage(m, streaming.value)),
))
const selfEditRecordRows = computed(() => shownRows.value.filter(m => m.messageKind === SELF_EDIT_KIND))
const groupedRows = computed(() => groupSelfEditRecords(shownRows.value,
  shownRows.value.find(m => m._key != null && m._key === streamingMessageKey.value) ?? null))
const displayMessages = computed(() => groupedRows.value.rows)

// Inline-subagent display state (collapsible blocks and run header labels)
// lives in useChatSubagents. Pure derivation over displayMessages; merging
// saved rows (useChatSavedRows below) is a separate concern.
const {
  subagentRunSlices,
  initSubagentCollapsedState,
  toggleSubagentRun,
  subagentBlockLabel,
  subagentBlockStatus,
} = useChatSubagents(displayMessages)

// Wire useChatConversation's loadConversation side effects now that the leaf
// composables exist (they read the conversation's messages, so it was created
// first — this closes that construction-order cycle). The hooks only fire at
// load time, so the deep-link resolution below (which can call loadConversation
// synchronously on its immediate watch) sees them already populated. focusInput
// is a hoisted function declaration, so referencing it here is safe.
convHooks.beforeLoad = () => {
  stopVideoPolling() // don't leak a prior convo's poll loop
  followedConvoId.value = null
  rowsConvoId.value = null
  pendingQuote.value = null
}
convHooks.afterLoad = (msgs) => {
  initSubagentCollapsedState(msgs)
  scrollToBottom()
  focusInput()
  startVideoPolling() // resume progress polling for any pending video placeholder
  // Opened only on rows of this conversation, so a turn's frames and merges never land on the previous one's.
  followedConvoId.value = selectedConvoId.value
  rowsConvoId.value = selectedConvoId.value
}
convHooks.afterPrepend = older => initSubagentCollapsedState(older)

// Merges the rows the conversation stream says were saved, applying the subagent-collapse default to the runs a merge
// adds; placed after useChatSubagents for that dep.
const { mergeSavedRows, holdingRows } = useChatSavedRows({
  messages, selectedConvoId, initSubagentCollapsedState, appendRows: appendFollowing,
})

// The open conversation's queue: whether Stop can stop its turn, and the messages queued behind it.
const {
  stoppable,
  queueSize,
  stopDropsQueue,
  pending: queuedMessages,
  line: queueLine,
  running: queueRunning,
  limit: queueLimit,
  channel: queueChannel,
  bot: queueBot,
  timezone: queueTimezone,
  loadedFor: queueLoadedFor,
  alwaysInterrupt: queueAlwaysInterrupt,
  answered: queueAnswered,
  interrupted: queueInterrupted,
  readQueue,
  showQueued,
  clearStoppable,
} = useChatQueue({ selectedConvoId, streaming, streamUp: conversationStreamUp })
// On a voice conversation Stop discards everything queued behind the turn, a waiting subagent result too, so the button
// says so (JF-202); on every other conversation the next message runs instead (JF-197b, JF-227).
const stopDrops = computed(() => (stopDropsQueue.value ? queueSize.value : 0))
const stopLabel = computed(() => stopDrops.value
  ? `Stop and drop ${stopDrops.value} queued`
  : 'Stop generating')
// Numbered as the Queue panel numbers them: among what will run, a paused one with no place to give. A request its turn
// took has left the server's line but is held here until that turn's init brings its saved row: it is being sent, and
// the rest are numbered as the line now holds them, as the Queue shows them meanwhile. A send shown before a read lists
// it carries no id, and is the operator's: while the list is held it is the line's entry with its words that no other
// row claims, else it waits behind every row ahead of it. On a Telegram, Slack or WhatsApp conversation only the
// operator's own show (M1-31): its senders' wait in the Queue alone. `label` is what the live region says of a send
// that queued.
const queuedRows = computed(() => {
  const line = queueLine.value
  const channel = isChannelQueue(queueChannel.value)
  const listed = new Map(line.flatMap(q => (q.id == null ? [] : [[q.id, q] as const])))
  const claimed = new Set(queuedMessages.value.flatMap(q => (q.id == null ? [] : [q.id])))
  let last = 0
  const claim = (q: QueuedMessageView): QueuedMessageView => {
    const match = line.find(l => l.id != null && !claimed.has(l.id) && l.fromChat !== false && sameWords(l.text, q.text))
    if (match?.id == null) return { ...q, position: Math.max(q.position, last + 1) }
    claimed.add(match.id)
    return match
  }
  const rows = queuedMessages.value.flatMap((q) => {
    const now = q.id == null ? claim(q) : listed.get(q.id) ?? null
    if (now) last = Math.max(last, now.position)
    if (channel && q.id != null && !q.fromChat) return []
    return [{ q: now?.id == null ? q : { ...q, id: now.id }, now }]
  })
  if (channel) {
    return rows.map(({ q, now }) => {
      if (!now) return { ...q, taken: true, label: '', status: '' }
      const at = line.indexOf(now)
      const label = ownQueuedLabel(line, at < 0 ? line.length : at)
      return { ...q, taken: false, label, status: label }
    })
  }
  // Placed by each request's own entry, never by its row's index: a held list keeps its old order while the line read
  // since may have reordered.
  const ordered = [...line, ...rows.flatMap(r => (r.now && r.now.id == null ? [r.now] : []))]
    .sort((a, b) => a.position - b.position)
  const runPlace = runPlaces(ordered)
  const placeOf = new Map(ordered.map((q, k) => [q, runPlace[k]!]))
  return rows.map(({ q, now }) => {
    if (!now) return { ...q, taken: true, label: '', status: '' }
    const place = placeOf.get(now)!
    return {
      ...q,
      paused: now.paused,
      taken: false,
      label: now.paused ? 'Paused' : `Queued, position ${place}`,
      status: now.paused ? 'Paused' : queuedStatus(place),
    }
  })
})
/** A send's words as its answer gave them, against the server's text, which folds a Reply's quote in ahead of them. */
function sameWords(listed: string, sent: string) {
  return (splitQuotedReply(listed)?.reply ?? listed) === sent
}
// The bubble is outside the live region, so the region says where a send went; the next turn's start replaces it.
const queuedAnnouncement = ref('')
function showQueuedAndAnnounce(message: Parameters<typeof showQueued>[0]) {
  showQueued(message)
  checklistAnnouncement.value = null
  // Said by the place its bubble shows: the server's place counts the paused requests ahead of it.
  const row = queuedRows.value.findLast(r => !r.taken && r.position === message.position && sameWords(r.text, message.text))
  queuedAnnouncement.value = row?.label ?? `Queued, position ${message.position}`
}
// The checklist's start and finish (M1C's C8). Each holds the region until the progress label moves during the turn,
// kept with the label it was said beside since a list and a phase change from one frame land in one tick, or until
// the next turn starts: the turn's end, often the frame after the last step's, must not take the finish back unread.
const checklistAnnouncement = ref<{ text: string, label: string, at: number } | null>(null)
// Words a live region holds for only a frame or two may never be read, so a checklist start or finish keeps it this
// long before a Queue outcome replaces it.
const CHECKLIST_SAID_MS = 100
let queueOutcomeTimer: ReturnType<typeof setTimeout> | undefined
// The Queue panel speaks here too (M1 D53): its own region would sit in a body that folding hides, while its header's
// actions work folded. Emptied first, so the same words said twice are said twice. Once said, the checklist's words
// are not said again when the outcome's are cleared.
function announceQueueOutcome(text: string) {
  clearTimeout(queueOutcomeTimer)
  queuedAnnouncement.value = ''
  const say = () => {
    const wait = checklistAnnouncement.value ? checklistAnnouncement.value.at + CHECKLIST_SAID_MS - Date.now() : 0
    if (wait > 0) {
      queueOutcomeTimer = setTimeout(say, wait)
      return
    }
    checklistAnnouncement.value = null
    queuedAnnouncement.value = text
  }
  void nextTick(say)
}
onBeforeUnmount(() => clearTimeout(queueOutcomeTimer))
watch(selectedConvoId, () => {
  clearTimeout(queueOutcomeTimer)
  queuedAnnouncement.value = ''
  checklistAnnouncement.value = null
})
// The page stays mounted across conversations, so the side panels' order and the rail the operator opened belong to
// the one they were opened in. Sync, so the reset lands before any panel reports for the new id: a deep link opens the
// conversation during setup, ahead of a panel's immediate report, and a queued reset then wiped that report for good.
watch(selectedConvoId, (id, before) => {
  // Finding the chat its link names opens no other one: reset, the outline docked for it would leave and come back.
  if (before === null && id !== null && id === linkedConvoId.value) return
  chatShell.reset()
}, { flush: 'sync' })

// The outline (JF-232). The reset above runs as the id changes (flush: 'sync'), ahead of any watcher of the outline's,
// so the outline's report for the conversation that opened always lands after the frame forgot the last one's.
const outlineAnnouncement = ref('')
const outlineRunning = computed(() => streaming.value)
const {
  outline: outlineData,
  shown: outlineShown,
  loading: outlineLoading,
  currentId: outlineCurrentId,
  currentGroup: outlineCurrentGroup,
  folded: outlineFolded,
  setFolded: setOutlineFolded,
  highlight: outlineHighlight,
  jump: jumpToPrompt,
  jumpToGroup,
  jumpToStart,
  jumpToEnd,
} = useChatOutline({
  conversationId: selectedConvoId,
  openingId,
  rowsOf: followedConvoId,
  messages,
  messagesEl,
  hasOlderMessages,
  loadingOlder,
  loadOlderMessages,
  keepViewport,
  revealAt,
  scrollToBottom,
  announce: (text) => {
    outlineAnnouncement.value = text
  },
  shell: chatShell,
  running: outlineRunning,
})

// Made after the reset above, so its report for the conversation that opened lands after the frame forgot the last one.
const btw = useChatBtw({ selectedConvoId, selectedAgentId, shell: chatShell })

// The rail's Background section (JF-207). Its reports to the frame are made here, since the rail slot renders only
// while the rail shows, and once a read has answered for the open conversation, so the frame never docks on a report
// that only meant "not read yet". An ended row keeps the rail until the operator has seen it.
const backgroundWork = useChatBackgroundWork(selectedConvoId, computed(() => chatShell.rail.value.shown))
chatShell.expectReport('rail', 'background')
const backgroundShown = computed(() => backgroundWork.running.value.length + backgroundWork.ended.value.length > 0)
const backgroundOpenCounts = computed(() => openCounts(backgroundWork.running.value))
watch([backgroundWork.loadedFor, backgroundShown, () => backgroundOpenCounts.value.join()], () => {
  if (backgroundWork.loadedFor.value == null || backgroundWork.loadedFor.value !== selectedConvoId.value) return
  const n = backgroundWork.running.value.length
  const parts = backgroundOpenCounts.value
  chatShell.setAvailable('rail', backgroundShown.value, 'background')
  // The toggle shows one number, so when the work stands more than one way their sum leads the name (WCAG 2.5.3).
  chatShell.setBadge('background', n, parts.length > 1 ? `${n} in the background (${parts.join(', ')})` : parts[0] ?? '')
})

// The Queue section's reports to the frame, made here since the rail slot renders only while the rail shows, and, as
// Background's, once a read has answered for the open conversation: the rail docks by itself only once a request waits,
// while its toggle stays on every web conversation so the empty Queue is reachable (M1 D10). A Telegram, Slack or
// WhatsApp conversation's line is its senders', which the read-only view lists while one waits; a voice or app
// conversation has no Queue (D51).
const queueIsOperators = computed(() => queueChannel.value === 'web')
const queueIsReadOnly = computed(() => isChannelQueue(queueChannel.value))
const queueShown = computed(() => queueIsOperators.value || queueIsReadOnly.value)
chatShell.expectReport('rail', 'queue')
// The Queue's Side subpanel (JF-233). A side starts only from one of Chat's own conversations, whose Queue lists it.
const sides = useChatSides({ selectedConvoId, selectedAgentId, startsSides: queueIsOperators })
const sidesListed = computed(() => queueIsOperators.value && (sides.sides.value.length > 0 || sides.note.value != null))
const queueActions = useChatQueueActions({
  conversationId: selectedConvoId,
  line: queueLine,
  running: queueRunning,
  limit: queueLimit,
  interrupted: queueInterrupted,
  answered: queueAnswered,
  alwaysInterrupt: queueAlwaysInterrupt,
  reread: () => readQueue(),
  announce: announceQueueOutcome,
})
const queueWaiting = computed(() => queueLine.value.filter(q => q.id != null).length)
const queuedBubbles = computed(() => queuedRows.value.map((q) => {
  const sending = q.taken || (q.id != null && queueActions.sending.value.has(q.id))
  return {
    ...q,
    key: q.id == null ? `queued-${q.position}-${q.text}` : `queued-${q.id}`,
    // Sent, it runs whatever pause it held: the server clears it, and M1-61 is drawn as M1-59.
    paused: q.paused === true && !sending,
    sending,
  }
}))
const queueArrivals = ref(0)
// A conversation's first read is no arrival: only a read that lists more than the one before it on the same conversation.
let lastQueueCount: { convo: number | null, waiting: number } = { convo: null, waiting: 0 }
watch(queueLine, () => {
  const convo = queueChannel.value == null ? null : selectedConvoId.value
  if (convo != null && convo === lastQueueCount.convo && queueWaiting.value > lastQueueCount.waiting) queueArrivals.value++
  lastQueueCount = { convo, waiting: queueWaiting.value }
})
// Once shown, the running request keeps the rail in place too, so a Run now on the last request shows it answering; so do
// answered and interrupted requests, which never open it (D10).
const queueKeepsRail = computed(() => queueRunning.value != null || queueAnswered.value.length > 0 || queueInterrupted.value.length > 0)
// Side conversations are kept, as the By the way thread is, so they bring the rail as its exchanges do.
const queueHasContent = computed(() => queueWaiting.value > 0 || sidesListed.value
  || (queueKeepsRail.value && chatShell.rail.value.shown))
watch([selectedConvoId, queueLoadedFor, queueIsOperators, queueShown, queueHasContent, queueWaiting], () => {
  if (queueLoadedFor.value == null || queueLoadedFor.value !== selectedConvoId.value) return
  chatShell.setReachable('rail', queueIsOperators.value, 'queue')
  chatShell.setAvailable('rail', queueShown.value && queueHasContent.value, 'queue')
  chatShell.setBadge('queue', queueShown.value ? queueWaiting.value : 0, `${queueWaiting.value} waiting`)
}, { immediate: true })

// A /side leaves nothing in the transcript, so its outcome shows only in the Side subpanel: a closed rail opens on it,
// unless the operator has begun the next message, whose typing an overlay taking focus would cut short.
// The Queue section expands on each outcome too, a refusal's note included, which names no side to reveal.
const sideRevealTick = ref<number | null>(null)
watch(selectedConvoId, () => {
  sideRevealTick.value = null
})
watch(sides.outcomes, async () => {
  sideRevealTick.value = (sideRevealTick.value ?? 0) + 1
  await nextTick()
  if (!chatShell.rail.value.shown && input.value === '') chatShell.toggle('rail', 'chat-message-input')
})
const sidesRunning = computed(() => queueIsOperators.value ? sides.sides.value.filter(s => s.state === 'running').length : 0)
// By the way's Continue (JF-693): a side starts only from one of Chat's own conversations. Before the queue's read
// names the channel, the server's refusal says so instead.
const btwContinueRefusal = computed(() => {
  if (serviceAgent.value) return SERVICE_AGENT_SIDES
  return queueChannel.value != null && !queueIsOperators.value ? 'this conversation began outside Chat' : null
})
async function continueBtw(key: string) {
  if (await btw.continueAsSide(key) != null) void sides.reload()
}
watch(sidesRunning, (n) => {
  chatShell.setBadge('queue.sides', n, `${n} side ${n === 1 ? 'conversation' : 'conversations'} running`)
}, { immediate: true })

// M1-63: Always interrupt is on, which a closed rail would hide. The chip opens the rail on it.
const interruptsChip = computed(() => queueIsOperators.value && queueActions.alwaysInterrupt.value)
// Beside a capability pill, the chip leaves the footer's even side tracks too narrow below 30rem: they squeeze the attach
// and record buttons into a column (390 px with Think). There each side track takes its buttons' width, and below
// 28.5rem, where the chip's word no longer fits beside Stop and Send, the chip keeps only its icon.
// The Think pill's off look, for a media pill the agent's switch turns off.
const MEDIA_PILL_OFF_CLS = 'border border-border text-fg-muted'
const interruptsChipCrowded = computed(() => interruptsChip.value
  && (thinkingSupported.value || visionSupported.value || audioSupported.value || videoSupported.value))
const composerForm = ref<HTMLFormElement | null>(null)
const queueRevealInterrupt = ref(false)
function showAlwaysInterrupt() {
  if (!chatShell.rail.value.shown) chatShell.toggle('rail', 'chat-interrupts-chip')
  queueRevealInterrupt.value = true
}
// M1-70: a stop marker whose request is still listed under Interrupted says where it went.
const interruptedByMarker = computed(() => new Map(queueInterrupted.value
  .filter(entry => entry.markerMessageId != null)
  .map(entry => [entry.markerMessageId!, entry])))
function interruptedLine(markerId: number | undefined): string | null {
  const entry = markerId == null ? undefined : interruptedByMarker.value.get(markerId)
  if (!entry) return null
  if (entry.interruptedFor == null) return 'Stopped. It’s in Queue › Interrupted.'
  const forWords = displayWords({ text: entry.interruptedFor, attachmentNames: [] }) || entry.interruptedFor
  return `Stopped to answer “${includedSubject(entry.interruptedFor) ?? firstWords(forWords)}” first. It’s in Queue › Interrupted.`
}

const { pending: mcpElicitations, remove: dropMcpElicitation } = useMcpElicitations(selectedConvoId)

// The bus replays nothing, so on a reconnect a record still drawn pending may have moved on, by a restart's boot sweep
// among others (D19). Read apart from the merges: a merge leaves a row it already shows as it was, metadata and all.
function refetchPendingSelfEditRecords(): Promise<LiveSelfEditRecord[]> | undefined {
  const convoId = selectedConvoId.value
  const pending = selfEditRecordRows.value
    .filter(m => m.id != null && recordMeta(m).state === 'pending')
    .map(m => m.id!)
  if (convoId == null || !pending.length) return undefined
  return fetchMessagesAfter(convoId, Math.min(...pending) - 1).then(rows => rows
    .filter(r => r.messageKind === SELF_EDIT_KIND && r.id != null)
    .map(r => ({ recordId: r.id!, metadata: recordMeta(r) })))
}

// Token-usage + cost meter (latest-turn usage, cumulative tokens, running cost
// with the replies recomputed only when idle, and the JCLAW-108 model-switch
// divider predicate) lives in useChatUsageMeter, deriving off displayMessages +
// streaming and the side answers' usage useChatBtw reads.
const {
  shouldShowModelSwitchIndicator,
  latestAssistantUsage,
  contextUsage,
  conversationCumulativeTokens,
  conversationCostSummary,
} = useChatUsageMeter(displayMessages, streaming, earlierUsages, btw.usages)

const meterContextWindow = computed(() => meterWindow(latestAssistantUsage.value, resolvedModel.value,
  (selectedModelInfo.value?.contextWindow as number | undefined) ?? null))

// A summary point worked out on another model's window would misstate the one now selected.
const meterCompactAt = computed(() => {
  const u = contextUsage.value
  return u.compactAt != null && u.measuredWindow === meterContextWindow.value ? u.compactAt : null
})

// The meter's counts come from the open conversation's row, fetched when the 50 conversations the page lists do not
// include it, and again when useChatStream, set up below, hears that a compaction outside a turn changed it.
const meterRowRevision = ref(0)
const meterConversation = useOpenConversationRow(selectedConvoId, currentConversation, streaming, meterRowRevision)
const sideOf = computed(() => meterConversation.value?.sideOf ?? null)
const sideReadOnly = computed(() => serviceAgent.value && sideOf.value != null)
/** The last row a side conversation copied from its parent, which the "Started from" divider follows; -1 for none shown. */
const sideStartIdx = computed(() => {
  const through = meterConversation.value?.sideInheritedThrough
  if (sideOf.value == null || through == null) return -1
  let last = -1
  displayMessages.value.forEach((m, i) => {
    if (typeof m.id === 'number' && m.id <= through) last = i
  })
  return last
})

// Hand-off from the Apps "Create app" affordance: ?compose=<request> prefills
// the composer with the app-creator request so the operator can review + send.
// Strip the query afterward so an in-page nav / refresh doesn't re-prefill.
onMounted(async () => {
  const compose = route.query.compose
  if (typeof compose === 'string' && compose.trim()) {
    input.value = compose
    router.replace({ query: { ...route.query, compose: undefined } })
    // Programmatic v-model writes don't fire the textarea's @input handler, so
    // grow the composer to fit the prefilled request ourselves (after nextTick
    // flushes the new value into the DOM, so scrollHeight reflects it).
    await nextTick()
    autoResize()
    focusInput()
  }
})

// Deep-link: once conversations are loaded, find and select the target conversation.
// The useFetch URL function above re-fires when selectedAgentId changes, so we
// watch the conversations data to detect when the right agent's list arrives.
if (deepLinkConvoId) {
  const stopDeepLink = watch(conversations, async (convos) => {
    if (!convos || !agents.value?.length) {
      linkedConvoId.value = null
      return
    }

    try {
      // Check if the target conversation is in the current agent's list
      if (convos.some(c => c.id === deepLinkConvoId)) {
        // It's in the current list — route through loadConversation so the
        // JCLAW-170 tool-calls hydration runs; skipping it here was the cause
        // of the "N × 1 tool call" split render on first page load.
        await loadConversation(deepLinkConvoId)
        initializing.value = false
        stopDeepLink()
        return
      }

      // Not in the current agent's list — resolve via direct fetch (works for
      // any channel including subagent transcripts).
      if (initializing.value) {
        await resolveAndLoadConversation(deepLinkConvoId)
        initializing.value = false
        stopDeepLink()
      }
    }
    finally {
      linkedConvoId.value = null
    }
  }, { immediate: true })

  // Safety: don't leave the watcher running forever
  onUnmounted(() => stopDeepLink())
}
else {
  // No deep-link — mark init done once mounted so the agent watcher works normally: the first agent change clears the
  // chat even before the conversation list next refreshes.
  onMounted(() => {
    initializing.value = false
  })
}

// Land the cursor in the composer textarea so the user can start typing
// immediately. Used after loadConversation (deep-link from /conversations,
// in-page Recents click, or any other entry that lands on a fresh
// conversation) and after newChat (reset state, ready for a new turn).
//
// nextTick guards two race conditions: (1) the textarea's :disabled binding
// flips with the read-only transcript mode, and a synchronously-disabled
// element silently rejects focus(); (2) on first deep-link load the
// template-ref is bound after the surrounding microtask, so a same-tick focus
// would no-op.
function focusInput() {
  nextTick(() => {
    chatInput.value?.focus()
  })
}

function replyToMessage(msg: Message) {
  // Not selectedConvoId or followedConvoId, which can name a conversation whose rows never landed: a quote taken from
  // the last one's rows still shown goes out naming no conversation, which the server marks.
  pendingQuote.value = { ...quoteFor(msg), conversationId: rowsConvoId.value }
  focusInput()
}

// A reminder toast's "Reply in chat" (JCLAW-1299): open a new chat of its agent, where the toast's navigation to a bare
// /chat lands, with the reminder quoted. The quote goes in once the agent's move has settled, or that move's drop takes it.
const replyHandoff = useChatReplyHandoff()
watch(replyHandoff, async (handoff) => {
  if (!handoff) return
  replyHandoff.value = null
  selectedAgentId.value = handoff.agentId
  await nextTick()
  if (selectedConvoId.value !== null) newChat()
  pendingQuote.value = handoff.quote
  focusInput()
}, { immediate: true })

// After a model pick, land the cursor back in the composer — the same focus
// the page does on load — so the user can start typing without a second click.
// The combobox suppresses reka-ui's default focus-return-to-trigger on a pick
// (see ChatModelCombobox's close-auto-focus handler); without that, reka's
// setTimeout(0) refocus would steal focus back from the composer.
function onModelPicked(key: string) {
  onModelKeyChange(key)
  focusInput()
}

// Sidebar Recents deep-link from within /chat: NuxtLink swaps the query
// without remounting the page, so the one-shot deep-link watcher above
// doesn't re-fire. This route-query watcher catches in-page navigations
// and loads the target conversation — switching agents when the target
// belongs to a different agent's list, or entering read-only subagent-
// transcript mode when the target belongs to a subagent (which isn't in
// the dropdown).
// The addresses this page's own replaces asked for, oldest first, that the route has not shown yet. One can reach the
// route after the page has moved on, as New Chat's does when a conversation opens before the router settles; read as
// the operator navigating, it started a second New Chat that left the conversation with no stream (JF-474). Showing
// an address drops it and the older ones its replace overtook, and a navigation the page never asked for drops all.
const ownAddresses: string[] = []

watch(() => route.query.conversation, async (raw) => {
  const own = ownAddresses.indexOf(String(raw ?? ''))
  if (own >= 0) {
    ownAddresses.splice(0, own + 1)
    return
  }
  ownAddresses.length = 0
  const id = raw ? Number(raw) : null
  // The sidebar's Chats link points at a bare /chat, so leaving a conversation
  // reaches this page as a dropped query on a component that never unmounts.
  if (!id) {
    if (!isEmptyChat.value) newChat()
    return
  }
  if (id === selectedConvoId.value) return
  const ownedByCurrent = conversations.value?.some(c => c.id === id) ?? false
  if (ownedByCurrent) {
    clearSubagentTranscript()
    await loadConversation(id)
    return
  }
  await resolveAndLoadConversation(id)
})

// The address follows the open conversation, so a reload or a copied link reopens it; replace keeps it out of history.
watch(selectedConvoId, (id) => {
  if (String(id ?? '') === String(route.query.conversation ?? '')) return
  ownAddresses.push(String(id ?? ''))
  // A replace that fails leaves only the address stale; it must not surface as an unhandled rejection.
  router.replace({ query: { ...route.query, conversation: id ?? undefined } }).catch(() => undefined)
})

function newChat() {
  // Leaving closes the conversation's stream, and a send still unanswered places nothing; the turn runs on.
  leaveView()
  linkedConvoId.value = null
  selectedConvoId.value = null
  messages.value = []
  clearSubagentTranscript()
  // Clear composer + streaming buffers so the new-chat boundary is a hard
  // reset: no half-typed prompt, no attachments carried over, no stale
  // reasoning/content placeholders. The context meter is derived from
  // messages, so emptying that is enough to zero the token counter.
  streamContent.value = ''
  streamReasoning.value = ''
  streamStatus.value = ''
  input.value = ''
  pendingQuote.value = null
  attachedFiles.value = []
  attachError.value = null
  focusInput()
}

/**
 * Landing-state predicate — true when there's no active conversation or
 * one being opened by its link, no messages in the in-memory buffer, and
 * nothing streaming. Drives the centered-hero composer layout and hides
 * the context meter (which has nothing to report yet).
 */
const isEmptyChat = computed(() =>
  selectedConvoId.value === null
  && openingId.value === null
  && messages.value.length === 0
  && !streaming.value,
)

// Composer attachment lifecycle (staged files, per-kind caps, previews,
// paperclip upload, voice recorder) lives in a dedicated composable so it's
// one cohesive unit. The page keeps only the read-only-transcript guarded
// event handlers below, which route into addAttachments.
const {
  fileInput,
  attachedFiles,
  attachError,
  attachmentPreviews,
  isRecording,
  addAttachments,
  removeAttachment,
  triggerFileUpload,
  toggleRecording,
  uploadAttachments,
} = useChatAttachments(configDataRef)

// The send flow and the turn renderer live in useChatStream: a send posts the turn, and every turn of the open
// conversation, this tab's own included, renders from the conversation stream it follows (followedConvoId). It
// composes useStreamMarkdownRender for the throttled bubble HTML and takes the cross-composable coordination it needs
// (conversation messages and row merges, the queue read, scroll, media-gen pollers, attachment upload, data refresh)
// as deps. streaming and streamReasoning are shared page refs (see the note by their declarations), so scroll/media —
// constructed before this — can read them without a cycle.
const {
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
} = useChatStream({
  messages,
  selectedConvoId,
  openingId,
  subagentTranscript,
  selectedAgentId,
  streaming,
  streamReasoning,
  followedConvoId,
  rowsConvoId,
  input,
  chatInput,
  attachedFiles,
  attachError,
  attachmentPreviews,
  uploadAttachments,
  scrollToBottom,
  followToBottom,
  openConversation: loadConversation,
  streamUp: conversationStreamUp,
  streamReplaying: conversationStreamReplaying,
  focusInput,
  imageGenTurnKey,
  startImageProgressPolling,
  browserSetupTurnKey,
  startBrowserSetupPolling,
  startVideoPolling,
  mergeSavedRows,
  holdingRows,
  readQueue,
  showQueued: showQueuedAndAnnounce,
  clearStoppable,
  refreshConversations,
  refreshAgents,
  pendingOverrides,
  applyPick,
  quote: pendingQuote,
  liveChecklist,
  askSide: text => !serviceAgent.value && (btw.askSide(text) || sides.startSide(text)),
})
watch(compactedTick, (tick) => {
  meterRowRevision.value = tick
})
// One divider per summary the agent reads, numbered as the conversation page numbers them, after the last message it
// covers; one whose messages all precede the rows shown waits for Load earlier messages to bring its place in.
const conversationSummaries = useConversationSummaries(selectedConvoId, compactedTick, compaction)
// The bus says live that a summary followed the reply the meter reads; after a reload only the summaries' times can.
// While a reply streams it may have read the summary, so only the bus decides then.
const meterSummarizedSinceReply = computed(() => {
  if (summarizedSinceReply.value || streaming.value) return summarizedSinceReply.value
  const msgs = displayMessages.value
  for (let i = msgs.length - 1; i >= 0; i--) {
    const m = msgs[i]
    if (m?.role !== 'assistant' || !m.usage) continue
    const replyAt = m.createdAt ? Date.parse(m.createdAt) : Number.NaN
    return Number.isFinite(replyAt)
      && conversationSummaries.value.some(c => c.status === 'live' && Date.parse(c.compactedAt) > replyAt)
  }
  return false
})
const summaryDividers = computed(() => {
  const placed = new Map<number, SummaryMarker[]>()
  if (selectedConvoId.value == null) return placed
  for (const [at, markers] of placeSummaryMarkers(displayMessages.value, conversationSummaries.value)) {
    const live = markers.filter(m => m.compaction.status === 'live')
    if (live.length && !(at === BEFORE_FIRST_MESSAGE && hasOlderMessages.value)) placed.set(at, live)
  }
  return placed
})
// An agent change clears the conversation; a send still unanswered places nothing in the next one.
watch(selectedAgentId, () => leaveView())

// Live "Prefilling… / Generating…" indicator with a running elapsed timer for
// the in-flight turn (useStreamProgress). `producing` flips true on the model's
// first sign of output — a reasoning or content delta, OR a tool call — which
// is exactly when the pre-first-token (prompt-prefill / model-load) window
// ends. Including tool calls matters for the tool-heavy `main` agent: a
// tool-first turn would otherwise sit on "Prefilling…" while a tool visibly
// executes above. Once producing latches, the label reads "Generating…" for
// the rest of the turn; the timer keeps slow local turns from looking hung.
const streamingMessage = computed(() => messages.value.find(m => m._key === streamingMessageKey.value) ?? null)
const streamProducing = computed(() =>
  !!streamContent.value || !!streamReasoning.value || !!streamingMessage.value?.toolCalls?.length,
)
// "Prefilling…" is meaningful only on a self-hosted model (a long, visible
// prompt-prefill / model-load window). Locality is the provider's declared
// classification — the Local subsection of Settings → LLM Providers — not
// something read off its baseUrl, which can point at loopback for a remote
// provider too. Remote turns show "Generating…" from the first frame.
// selectedModelKey is "<provider>::<modelId>".
const streamIsLocal = computed(() =>
  isLocalProvider(selectedModelKey.value.split('::')[0], configDataRef.value))

// JCLAW-1075: a chat-only model leaves the agent answering normally but never
// acting, which reads as a bad model rather than a configuration mismatch.
const activeModelInfo = computed(() => {
  const [provider, modelId] = selectedModelKey.value.split('::')
  return findProviderModel(providers.value, provider, modelId)
})
const modelCannotUseTools = computed(() => !modelSupportsTools(activeModelInfo.value))

// Fetched only once a tool-incapable model is actually selected — the rare
// case, so an ordinary session pays nothing for the notice.
const { data: agentToolsData, execute: loadAgentTools } = useLazyFetch<AgentTool[]>(
  () => `/api/agents/${selectedAgentId.value}/tools`,
  { default: () => [], immediate: false },
)
// For every agent: the withheld-skills notice reads it as well as the no-tools one. Kept with the agent it was fetched
// for, so a switch shows nothing until the new agent's list arrives rather than the previous agent's.
const agentSkillsFetched = ref<{ agentId: number, skills: AgentSkill[] } | null>(null)
const agentSkillLoads = useLatestRequest()
async function loadAgentSkills() {
  const agentId = selectedAgentId.value
  if (agentId == null) return
  const request = agentSkillLoads.begin()
  try {
    const skills = await $fetch<AgentSkill[]>(`/api/agents/${agentId}/skills`)
    if (agentSkillLoads.isCurrent(request)) agentSkillsFetched.value = { agentId, skills }
  }
  catch {
    // The notices keep their last state; the Skills page shows the same list.
  }
}
const agentSkillsData = computed(() =>
  agentSkillsFetched.value?.agentId === selectedAgentId.value ? agentSkillsFetched.value.skills : [])
watch(selectedAgentId, () => loadAgentSkills(), { immediate: true })
// A value the operator adds on the Skills page, or a turn that changed a skill, shows without a reload.
watch(streaming, (now, before) => {
  if (before && !now) loadAgentSkills()
})
onMounted(() => window.addEventListener('focus', loadAgentSkills))
onBeforeUnmount(() => window.removeEventListener('focus', loadAgentSkills))
watch([modelCannotUseTools, selectedAgentId], ([cannot, agentId]) => {
  if (!cannot || !agentId) return
  loadAgentTools()
}, { immediate: true })

// JF-327: the skills the agent is not offered until a value they need is set, as each turn it starts is told. A
// subagent transcript is another agent's, so it shows none.
const withheldSkills = computed<WithheldSkill[]>(() => {
  if (subagentTranscript.value) return []
  return agentSkillsData.value
    .filter(s => s.withheld)
    .map(s => ({
      folder: s.folderName || s.name,
      needs: s.needsValues ?? [],
      heldBySwitchedOff: s.heldBySwitchedOff ?? {},
      heldByNotOffered: s.heldByNotOffered ?? {},
      filledBySignIn: s.filledBySignIn ?? {},
    }))
})

const noToolsNotice = computed(() => {
  if (!modelCannotUseTools.value) return null
  const toolCount = agentToolsData.value?.length ?? 0
  const skillCount = agentSkillsData.value?.length ?? 0
  // Nothing configured means nothing lost — no notice worth showing.
  if (toolCount + skillCount === 0) return null
  return {
    modelLabel: activeModelInfo.value?.name || selectedModelKey.value.split('::')[1] || 'This model',
    toolCount,
    skillCount,
  }
})
const { label: streamPhaseLabel, elapsed: streamProgressElapsed } = useStreamProgress(streaming, streamProducing, streamIsLocal, streamStartedAt)

// The questions docked above the composer, one at a time and oldest first, whichever kind each is (D26).
const questionDock = useQuestionDock({
  selectedConvoId,
  requests: jclawEdits,
  elicitations: mcpElicitations,
  records: computed(() => selfEditRecordRows.value
    .filter(m => m.id != null)
    .map(m => ({ id: m.id!, meta: recordMeta(m) }))),
  liveRecords: liveSelfEditRecords,
  unfinishedCalls: computed(() => (streaming.value ? unfinishedCalls.value : null)),
})
const dockQuestion = questionDock.current
const dockPrompt = computed(() => (dockQuestion.value?.kind === 'self-edit' ? dockQuestion.value.request : null))
const dockElicitation = computed(() => (dockQuestion.value?.kind === 'elicitation' ? dockQuestion.value.elicitation : null))
provide(selfEditDockKey, {
  standing: questionDock.standing,
  conversationId: () => selectedConvoId.value,
})
// "Generating…" while a call of the turn still does work; once every one waits on the operator, what it waits for (D11).
const streamProgressLabel = computed(() => questionDock.waitingLabel.value ?? streamPhaseLabel.value)
const {
  items: checklistItems,
  running: checklistRunning,
  finishedAt: checklistFinishedAt,
  changes: checklistChanges,
  changedWhileHidden: checklistChangedWhileHidden,
  progress: checklistProgress,
  leave: checklistLeave,
} = useChatChecklist({
  conversationId: selectedConvoId,
  live: liveChecklist,
  stored: computed(() => currentConversation.value?.checklist),
  streaming,
  replaying: conversationStreamReplaying,
  shell: chatShell,
  announce: (text) => {
    queuedAnnouncement.value = ''
    checklistAnnouncement.value = { text, label: streamProgressLabel.value, at: Date.now() }
  },
})
watch(streamProgressLabel, (label) => {
  if (streaming.value && checklistAnnouncement.value && checklistAnnouncement.value.label !== label) checklistAnnouncement.value = null
})
// The region's one line per Background ending or failed Stop (M1 D53), until a turn starts or ends, or the stream's
// next phase replaces it. A cloud model's label reads "Generating…" from idle
// through the whole turn, so the label alone would keep the line for good. An ending is newer than a queued send's or
// the checklist's line still held, which would otherwise outrank it and keep it unsaid.
const backgroundAnnouncement = ref('')
watch(backgroundWork.announcement, (text) => {
  backgroundAnnouncement.value = text
  if (!text) return
  queuedAnnouncement.value = ''
  checklistAnnouncement.value = null
})
watch([streamProgressLabel, selectedConvoId, streamingMessageKey], () => {
  backgroundAnnouncement.value = ''
})

// Read by the progress lines' live region: a role="status" inserted together with its text is often never announced,
// so the region stays mounted and only this text changes. The label reads "Generating…" at idle, hence the gate.
const progressAnnouncement = computed(() => {
  if (btw.announcement.value != null) return btw.announcement.value
  if (sides.announcement.value != null) return sides.announcement.value
  if (queuedAnnouncement.value) return queuedAnnouncement.value
  if (checklistAnnouncement.value) return checklistAnnouncement.value.text
  if (backgroundAnnouncement.value) return backgroundAnnouncement.value
  return streaming.value ? streamProgressLabel.value : ''
})
watch(streamingMessageKey, (key) => {
  queuedAnnouncement.value = ''
  if (key) checklistAnnouncement.value = null
})

// Composer-local interaction glue (/model autocomplete, textarea keyboard +
// resize handlers, drop/paste/file-input routing, and the empty↔active FLIP
// animation) lives in useChatComposer. The composer <form> template stays in
// the page and binds chatInput / composerEl locally — no ref forwarding.
// JCLAW-1071: the "/" menu's options. Lazy — the conversations fetch above is
// already a top-level await, and the menu isn't needed until a key is pressed.
const { data: slashCommandsData } = useLazyFetch<SlashCommand[]>('/api/slash-commands', {
  default: () => [],
})
const slashCommands = computed(() => (slashCommandsData.value ?? [])
  .filter(c => !serviceAgent.value || (c.name !== 'btw' && c.name !== 'side')))

// JCLAW-1072: the /prompt picker's library. immediate:false — most turns never
// open it, so chat's cold boot shouldn't pay for the fetch; loadPrompts fires
// on first entry into /prompt context.
const {
  data: promptsData,
  pending: promptsLoading,
  execute: executePromptsFetch,
} = useLazyFetch<Prompt[]>('/api/prompts', { default: () => [], immediate: false })
const prompts = computed(() => promptsData.value ?? [])
let promptsRequested = false
function loadPrompts() {
  if (promptsRequested) return
  promptsRequested = true
  executePromptsFetch()
}

const {
  completer,
  composerEl,
  onInputKeydown,
  onInputEnter,
  pickAutocomplete,
  autoResize,
  handleFileUpload,
  handleDrop,
  handlePaste,
} = useChatComposer({
  input,
  providers,
  slashCommands,
  prompts,
  promptsLoading,
  loadPrompts,
  conversationId: selectedConvoId,
  messages,
  timezone: queueTimezone,
  chatInput,
  subagentTranscript,
  isEmptyChat,
  addAttachments,
  sendMessage,
})

// M1-75: the box holds a refused send again, and once a request leaves the line there is room for it.
watch(queueFull, (refused) => {
  if (!refused) return
  // The notice takes its height from the transcript, which the send had scrolled to its end.
  nextTick(() => {
    autoResize()
    followToBottom()
  })
  announceQueueOutcome(`Not queued: ${queueLimit.value} messages are waiting.`)
})
watch(queueWaiting, (now, was) => {
  if (now < was) queueFull.value = false
})

// A view's ui/message fills the composer and never sends; a draft already typed stays above a blank line.
provide(mcpAppHostKey, {
  conversationId: () => selectedConvoId.value,
  prefill: (text) => {
    input.value = input.value.trim() ? `${input.value.trimEnd()}\n\n${text}` : text
    nextTick(autoResize)
    focusInput()
  },
})

const formatAttachmentSize = formatSize

// D21: what gives way above the composer while a question waits, so its text and answers stay on screen.
const dockEl = ref<HTMLElement | null>(null)
const questionFloor = ref(0)
// An elicitation's sticky footer, which Tab must scroll a field clear of where the dock scrolls (WCAG 2.4.11).
const questionClearance = ref(0)
const dockFit = useDockFit({
  floor: questionFloor,
  hostEl: chatShell.host,
  hostHeight: chatShell.hostHeight,
  cardsHeight: chatShell.cardsHeight,
  dockEl,
  composerEl,
})
const dockFitMode = computed(() => {
  if (dockFit.value.short) return 'short'
  return dockFit.value.pad ? 'normal' : 'tight'
})
const dockStyle = computed(() => {
  const { short, dockMin, dockMax } = dockFit.value
  let maxHeight: string | undefined
  if (dockMax) maxHeight = short ? `${dockMax}px` : `min(50dvh, ${dockMax}px)`
  return {
    minHeight: dockMin ? `${dockMin}px` : undefined,
    maxHeight,
    scrollPaddingBottom: questionClearance.value ? `${questionClearance.value}px` : undefined,
  }
})

// D27: focus in a question that closes moves to the next question's first stop that is no answer, else the composer;
// never onto an Approve or a Submit, so Enter pressed twice cannot answer two questions.
const promptRef = ref<InstanceType<typeof SelfEditApprovalPrompt> | null>(null)
const elicitationRef = ref<InstanceType<typeof McpElicitationForm> | null>(null)
function questionRoot(): HTMLElement | null {
  return (promptRef.value?.$el ?? elicitationRef.value?.$el ?? null) as HTMLElement | null
}
function focusDockQuestion(composerHidden = false): boolean {
  if (promptRef.value) {
    promptRef.value.focusDetails()
    return true
  }
  if (composerHidden && elicitationRef.value) {
    elicitationRef.value.focusHeading()
    return true
  }
  const field = questionRoot()?.querySelector<HTMLElement>('input, select, textarea')
  field?.focus()
  return !!field
}
let focusInQuestion = false
// What held focus when short mode moved it into the question, until focus moves again.
let focusTakenFrom: HTMLElement | null = null
function onDocumentFocusIn(e: FocusEvent) {
  focusInQuestion = !!questionRoot()?.contains(e.target as Node)
  focusTakenFrom = null
}
onMounted(() => document.addEventListener('focusin', onDocumentFocusIn))
onBeforeUnmount(() => document.removeEventListener('focusin', onDocumentFocusIn))
watch(() => dockQuestion.value?.id, () => {
  // Read before the floor goes, which lifts short mode in this render. Where the message box was hidden, the next
  // question takes focus as short mode gives it, never in a field: the operator may still be typing.
  const composerHidden = dockFit.value.short
  const takenFrom = focusTakenFrom
  questionFloor.value = 0
  questionClearance.value = 0
  const active = document.activeElement
  if (!focusInQuestion || (active && active !== document.body && !questionRoot()?.contains(active))) return
  nextTick(() => {
    // Focus short mode took goes back where the operator left it, unless the next question's fit keeps that hidden. A
    // fit not yet measured is the loose one, and the watch below moves focus on again if short mode then hides it.
    if (takenFrom?.isConnected) {
      if (!dockFit.value.short) takenFrom.focus()
      else if (focusDockQuestion(true)) focusTakenFrom = takenFrom
      return
    }
    if (!focusDockQuestion(composerHidden)) focusInput()
  })
}, { flush: 'pre' })
// Only once short mode has hidden what held focus, the message box: a fit that leaves it on screen leaves focus where
// the operator put it.
watch(() => dockFit.value.short, (short) => {
  const active = document.activeElement
  if (!short || !(active instanceof HTMLElement) || active === document.body || questionRoot()?.contains(active)) return
  nextTick(() => {
    if (active.isConnected && active.getClientRects().length) return
    if (focusDockQuestion(true)) focusTakenFrom = active
  })
}, { flush: 'pre' })

// The voice overlay is modal and traps focus, so the question behind it says from inside it that it waits (D29).
const voiceWaiting = computed(() => {
  const q = dockQuestion.value
  if (!q) return null
  return q.kind === 'self-edit'
    ? { what: 'approve or decline a coding run that edits JClaw', deadline: timeOfDay(q.request.expiresAt) ?? '' }
    : { what: `answer ${q.elicitation.server}'s question`, deadline: timeOfDay(q.elicitation.expiresAt) ?? '' }
})

// Per-message user actions (copy/delete/edit/regenerate + the collapse toggles)
// live in useChatMessageActions. Placed after the composer + stream composables
// since regenerate/edit reach into the composer (autoResize) and stream
// (resendMessage). Its refs (copiedMessageId, tokStatsHoverKey) + handlers wire
// straight into the ChatMessage rows.
const {
  actionError,
  copiedMessageId,
  tokStatsHoverKey,
  copyMessage,
  copyReasoning,
  deleteMessage,
  deleteAttachment,
  editUserMessage,
  regenerateMessage,
  toggleThinking,
  toggleToolCalls,
  toggleToolCallExpansion,
} = useChatMessageActions({
  messages,
  selectedConvoId,
  streaming,
  input,
  chatInput,
  resendMessage,
  autoResize,
})

// JCLAW-25: expose the attachment-gate surface so vitest can exercise the
// visionSupported refusal without needing to synthesize a drag-drop or
// file-input event. Kept minimal — only the symbols the tests assert
// against are surfaced. Hoisting defineExpose above the top-level awaits
// would require moving attachedFiles + addAttachments + the vision/audio
// computed refs ahead of the `await useFetch('/api/config')` call, which
// breaks the config-driven capability gates. Accepting the lint rule's
// runtime-timing concern as a known tradeoff: the test harness does its
// mountSuspended wait before calling the exposed method, so the async
// gap doesn't manifest in practice.
// eslint-disable-next-line vue/no-expose-after-await
defineExpose({ addAttachments, attachedFiles, attachError, loadConversation, messages, resolveAndLoadConversation,
  subagentTranscript })

function exportConversation() {
  if (!displayMessages.value.length) return
  const convo = conversations.value?.find(c => c.id === selectedConvoId.value)
  const title = convo?.preview || 'conversation'
  const lines: string[] = [`# ${title}\n`]
  for (const msg of displayMessages.value) {
    if (msg.role === 'user') {
      // A steered Ask's content is the framing the model was sent, not what the operator wrote.
      const labels = requestLabels(msg)
      lines.push(labels.length ? `## User (${labels.join(' · ')})\n\n${wordsOf(msg)}\n` : `## User\n\n${msg.content}\n`)
    }
    else if (msg.role === 'assistant') {
      lines.push(`## Assistant\n\n${msg.content}\n`)
    }
  }
  const blob = new Blob([lines.join('\n')], { type: 'text/markdown' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `${title.replaceAll(/[^a-zA-Z0-9 ]/g, '').replaceAll(/\s+/g, '-').toLowerCase()}.md`
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}
</script>

<template>
  <div class="absolute inset-0">
    <!--
      Pinned to main's edges so it fills whatever height main has: a status banner above
      main shrinks it, and the old viewport-height calc overflowed main by the banner's
      height, leaving a hidden scroll range and the composer's bottom off-screen.
    -->
    <!--
      The progress lines' one live region, mounted for the page's life and outside the message
      list, which unmounts on an empty chat. This root is positioned, so sr-only stays inside it.
    -->
    <p
      data-testid="chat-progress-announcer"
      class="sr-only"
      role="status"
      aria-live="polite"
    >
      {{ progressAnnouncement }}
    </p>
    <!-- The outline's polite live region, as for the progress lines; an output element would present it as a computed result. -->
    <p
      data-testid="chat-outline-announcer"
      class="sr-only"
      role="status"
      aria-live="polite"
    >
      {{ outlineAnnouncement }}
    </p>
    <!-- The dock's own status, outside the dock so it outlives each prompt: a question's arrival and what came of it. -->
    <p
      data-testid="self-edit-approval-status"
      class="sr-only"
      role="status"
    >
      {{ questionDock.announcement.value }}
    </p>
    <!-- The empty state's hero carries the visible h1; an open conversation keeps the page's heading for screen readers. -->
    <h1
      v-if="!isEmptyChat"
      class="sr-only"
    >
      Chat with {{ selectedAgent?.name ?? 'your agent' }}
    </h1>
    <ChatShell
      :empty="isEmptyChat"
      :opening="linkedConvoId !== null && !outlineShown"
    >
      <template #header>
        <!--
          Chat header — Unsloth-style: compact agent selector on the left,
          searchable model combobox centered, context meter on the right.
          The per-turn Thinking level select moved out of the header;
          the Think pill in the composer footer owns on/off, and the level is
          controlled from the agent detail page.
        -->
        <!--
          Three-zone header. While the conversation column is 34rem or wider, a grid whose two side columns are equal
          and may shrink keeps the model combobox on the row midpoint while the agent select truncates beside it;
          absolute centering let the combobox cover the select below about 1,180px. Narrower, the row wraps and the
          combobox takes a line of its own. It follows the column, not the viewport: two docked side panels leave a
          1440 px window a 624 px column. The container is the outer element, since a container query never
          matches the container itself.
        -->
        <!--
          border-b uses neutral-300/700, a softer line than --border, so
          the header lifts without a hard division.
        -->
        <div
          data-testid="chat-header"
          class="@container/conv min-w-0 border-b border-neutral-300 dark:border-neutral-700"
        >
          <div
            class="relative px-3 py-2 flex flex-wrap items-center gap-2
                   @[34rem]/conv:grid @[34rem]/conv:grid-cols-[minmax(0,1fr)_auto_minmax(0,1fr)]"
          >
            <!-- @max-[34rem]/conv:flex-1: the selector takes what the meter leaves, so the two share a row when it wraps. -->
            <div class="flex items-center gap-1.5 min-w-0 @max-[34rem]/conv:flex-1">
              <ChatShellToggle panel="outline" />
              <ChatAgentSelector
                v-model="selectedAgentId"
                :agents="agents"
                class="flex-1"
                @picked="focusInput"
              />
            </div>
            <!-- -my: the combobox is 6px taller than the row the selector sets; the header keeps the height it had when the combobox sat out of flow. -->
            <div
              class="min-w-0 @max-[34rem]/conv:order-last @max-[34rem]/conv:basis-full @max-[34rem]/conv:flex
                     @max-[34rem]/conv:justify-center @[34rem]/conv:-my-[3px]"
            >
              <ChatModelCombobox
                :providers="providers"
                :model-key="selectedModelKey"
                :status-tone="streaming ? 'busy' : (selectedAgent?.providerConfigured === false ? 'offline' : 'ok')"
                @update:model-key="onModelPicked"
              />
            </div>
            <span class="ml-auto flex items-center gap-1.5">
              <ChatContextMeter
                v-if="!isEmptyChat"
                :prompt-tokens="contextUsage.prompt"
                :completion-tokens="contextUsage.completion"
                :context-window="meterContextWindow"
                :compact-at="meterCompactAt"
                :summarized-since-reply="meterSummarizedSinceReply"
                :cumulative-tokens="conversationCumulativeTokens"
                :message-count="meterConversation?.messageRowCount ?? null"
                :user-prompt-count="meterConversation?.userPromptCount ?? null"
                :compaction-count="meterConversation?.compactionCount ?? null"
                :cost-label="conversationCostSummary?.label ?? null"
                :cost-tooltip="conversationCostSummary?.tooltip ?? null"
                :cost-split="conversationCostSummary?.split ?? null"
                :turn-count="conversationCostSummary?.turnCount ?? null"
                :side-answer-count="conversationCostSummary?.sideAnswerCount ?? null"
              />
              <ChatShellToggle
                panel="rail"
                :checklist="checklistProgress"
              />
            </span>
          </div>
        </div>
      </template>
      <template #notices>
        <!--
          A pair of spacers (top + bottom) in the frame's column that
          reflow between 0 and 1fr. When the chat is empty the spacers
          grow so the hero + composer sit at vertical center, and
          ChatShell's `empty` keeps its overlay host from taking a share;
          when a conversation is active they collapse and the messages
          scroller takes over. The flex reflow itself is instant — the
          composer's apparent travel from centered to docked is animated
          via a FLIP watcher (see composerEl ref above) that snapshots the
          composer's rect before/after the reflow and interpolates the
          delta. Mirrors Unsloth Studio's motion.div layoutId mechanism.
        -->
        <!-- Top spacer: grows to push content toward vertical center on empty. -->
        <div
          class="shrink-0 basis-0"
          :style="{ flexGrow: isEmptyChat ? 1 : 0 }"
          aria-hidden="true"
        />

        <!--
          Empty-state hero: fades + slides down from above on enter,
          unmounts instantly on leave. The 500ms duration and easing
          match the composer's FLIP (above) so when the user starts a
          new conversation the hero descends from the top while the
          composer ascends from the bottom and they settle into the
          centered layout together. Leave is instant because the
          composer's FLIP carries the empty→active visual continuity;
          a leave-active fade would keep the hero positioned in the
          DOM after the spacers collapsed, producing layout jump.
        -->
        <Transition
          enter-active-class="transition-all duration-500 ease-[cubic-bezier(0.32,0.72,0,1)]"
          enter-from-class="opacity-0 -translate-y-8"
          enter-to-class="opacity-100 translate-y-0"
        >
          <div
            v-if="isEmptyChat"
            class="mx-auto w-full max-w-3xl flex flex-col items-center gap-3 px-4 pb-4 text-center"
          >
            <img
              src="/clawdia-typing.webp"
              alt=""
              class="h-32 w-auto select-none"
            >
            <h1 class="text-2xl font-semibold text-fg-strong">
              Chat with your agent
            </h1>
            <p class="text-sm text-fg-muted">
              Pick an agent, pick a model, and start a new conversation.
            </p>
          </div>
        </Transition>

        <!--
          JCLAW-934: re-embed progress. Started from Settings, so the chat has to
          discover a run already in flight — the component polls rather than taking a
          prop. Renders nothing when no run is active.
        -->
        <ChatReembedNotice />

        <!-- JCLAW-1075: says why the agent can't act, before the user concludes
             the model is bad. Sits with the other conversation-level notices. -->
        <ChatNoToolsNotice
          v-if="noToolsNotice"
          :model-label="noToolsNotice.modelLabel"
          :tool-count="noToolsNotice.toolCount"
          :skill-count="noToolsNotice.skillCount"
        />

        <ChatWithheldSkillsNotice
          v-if="withheldSkills.length && selectedAgentId != null"
          :agent-id="selectedAgentId"
          :skills="withheldSkills"
        />

        <!--
          JCLAW-274: subagent-transcript banner. Surfaces above the message
          list when {@code subagentTranscript} is set — i.e. the user landed
          on this conversation via a "View transcript" link from /subagents
          or a {@code subagent_announce} card. The composer is disabled
          below; this banner makes the read-only state obvious so the user
          doesn't try to type and wonder why nothing sends.
        -->
        <div
          v-if="subagentTranscript"
          data-testid="subagent-transcript-banner"
          class="mx-auto w-full max-w-3xl px-4 pt-3"
        >
          <div
            class="flex items-center gap-2 px-3 py-2 text-xs bg-blue-50 dark:bg-blue-400/10
                   border border-blue-200 dark:border-blue-400/20 text-blue-700 dark:text-blue-300 rounded"
          >
            <span class="font-mono uppercase tracking-wide">Read-only</span>
            <span>Subagent transcript for <strong>{{ subagentTranscript.agentName }}</strong></span>
            <NuxtLink
              v-if="subagentTranscript.parentConversationId"
              :to="`/chat?conversation=${subagentTranscript.parentConversationId}`"
              data-testid="subagent-transcript-back"
              class="ml-auto shrink-0 underline-offset-2 hover:underline"
            >
              ← Back to conversation
            </NuxtLink>
          </div>
        </div>
        <!-- D23: a side conversation names the one it started from, which it outlives. -->
        <div
          v-else-if="sideOf"
          data-testid="side-conversation-banner"
          class="mx-auto w-full max-w-3xl px-4 pt-3"
        >
          <!-- The title wraps rather than truncates: nothing else on the page shows it whole, and a cut would take
               ", which was deleted" with it. -->
          <div
            class="flex items-start gap-2 px-3 py-2 text-xs bg-blue-50 dark:bg-blue-400/10
                   border border-blue-200 dark:border-blue-400/20 text-blue-700 dark:text-blue-300 rounded"
          >
            <span class="min-w-0 flex-1 break-words">Side conversation of <strong>“{{ sideOf.title }}”</strong><template v-if="sideOf.deleted">, which was deleted</template></span>
            <NuxtLink
              v-if="!sideOf.deleted"
              :to="`/chat?conversation=${sideOf.id}`"
              data-testid="side-conversation-back"
              class="shrink-0 inline-block py-1 -my-1 rounded-sm underline-offset-2 hover:underline
                     focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
            >
              <span aria-hidden="true">←</span> Back
            </NuxtLink>
          </div>
        </div>
      </template>
      <template #transcript>
        <!--
          Messages — overscroll-contain stops trackpad/wheel momentum
          from chaining into the ancestor <main> if a height mismatch
          ever re-introduces a scroll range there (e.g. when the API
          status banner is visible). Without it, aggressive scroll in
          this list could push the chat header up out of view.
          relative makes the list the containing block of the messages'
          sr-only text, which otherwise overflows into <main> (JCLAW-1439).
        -->
        <div
          v-if="!isEmptyChat"
          id="chat-transcript"
          ref="messagesEl"
          data-testid="chat-messages-scroll"
          tabindex="-1"
          :aria-busy="loadingOlder"
          class="relative isolate flex-1 min-h-0 overflow-y-auto overflow-x-hidden overscroll-contain px-4"
          :class="[SCROLL_JUMP_CLEARANCE, dockFit.pad ? 'py-6' : 'py-0']"
        >
          <!--
          Unsloth-style centered content column: the scroll container
          stays full-width so the scrollbar tracks the window edge, but
          each turn sits inside a max-w-3xl rail that keeps long lines
          readable regardless of viewport width.

          `px-4` mirrors the composer wrapper's internal padding so the
          rail's usable content box aligns exactly with the composer
          form's visible borders — message text won't overhang the
          card's left edge, and the user bubble's right edge won't stick
          past the card's right edge.
        -->
          <div class="mx-auto w-full max-w-3xl px-4 space-y-5">
            <div
              v-if="hasOlderMessages || loadingOlder"
              class="flex justify-center"
            >
              <button
                ref="loadOlderButton"
                type="button"
                data-testid="chat-load-older"
                :aria-disabled="loadingOlder"
                :aria-busy="loadingOlder"
                class="text-xs text-fg-muted underline underline-offset-2 hover:text-fg-strong"
                @click="loadEarlierMessages"
              >
                {{ loadingOlder ? 'Loading earlier messages…' : 'Load earlier messages' }}
              </button>
            </div>
            <ChatSummaryDivider
              v-for="marker in summaryDividers.get(BEFORE_FIRST_MESSAGE) ?? []"
              :key="`summary-${marker.compaction.id}`"
              :marker="marker"
              :conversation-id="selectedConvoId!"
            />
            <template
              v-for="(msg, msgIdx) in displayMessages"
              :key="msg.id ?? msg._key"
            >
              <ChatMessage
                :msg="msg"
                :msg-idx="msgIdx"
                :render-token="messageRenderToken(msg)"
                :agent-id="effectiveDisplayAgentId"
                :streaming="streaming"
                :copied-message-id="copiedMessageId"
                :streaming-message-key="streamingMessageKey"
                :stream-content="streamContent"
                :stream-content-html="streamContentHtml"
                :stream-reasoning-html="streamReasoningHtml"
                :video-job-status="videoJobStatus"
                :image-gen-turn-key="imageGenTurnKey"
                :image-gen-percent="imageGenPercent"
                :tok-stats-hover-key="tokStatsHoverKey"
                :run-slice="subagentRunSlices[msgIdx] ?? null"
                :run-label="subagentRunSlices[msgIdx] ? subagentBlockLabel(subagentRunSlices[msgIdx]!.runId, displayMessages) : ''"
                :run-status="subagentRunSlices[msgIdx] ? subagentBlockStatus(subagentRunSlices[msgIdx]!.runId, displayMessages) : ''"
                :show-model-switch="shouldShowModelSwitchIndicator(msgIdx)"
                :mcp-apps="!subagentTranscript"
                :self-edit-records="groupedRows.attached.get(msg)"
                :stop-line="msg.messageKind === 'stop_marker' ? interruptedLine(msg.id) : null"
                @toggle-subagent-run="toggleSubagentRun"
                @delete-attachment="deleteAttachment"
                @toggle-tool-calls="toggleToolCalls"
                @toggle-tool-call-expansion="toggleToolCallExpansion"
                @toggle-thinking="toggleThinking"
                @copy-reasoning="copyReasoning"
                @copy-message="copyMessage"
                @edit-user-message="editUserMessage"
                @delete-message="deleteMessage"
                @regenerate-message="regenerateMessage"
                @reply-message="replyToMessage"
                @set-tok-stats-hover-key="tokStatsHoverKey = $event"
              />
              <ChatSummaryDivider
                v-for="marker in summaryDividers.get(msgIdx) ?? []"
                :key="`summary-${marker.compaction.id}`"
                :marker="marker"
                :conversation-id="selectedConvoId!"
              />
              <ChatSideStartDivider
                v-if="sideOf && msgIdx === sideStartIdx"
                :parent="sideOf"
              />
            </template>
            <!--
              In-flight turn progress. Shown for the whole turn (its init to
              its terminal frame) with an elapsed timer counted from the
              turn's start, so a slow turn no longer looks hung and a late
              view shows how long it has run. Two phases off client-observable
              stream state, unless every running call waits on the operator,
              when it says what for:
                • "Prefilling…" — stream open, no token yet (prompt prefill /
                  model load; the GPU-busy-but-blank window, esp. on local
                  models). This is the gap the old pre-first-byte placeholder
                  covered.
                • "Generating…" — the first reasoning or content delta landed.
              The reasoning card / markdown body render independently in the
              message above; this line only adds the phase + elapsed affordance.
              a11y: the page's progress announcer speaks the phase label; the
              per-second timer is aria-hidden so browsing past it reads no clock.
            -->
            <div
              v-if="streaming"
              class="flex items-center gap-2 text-base text-fg-muted"
              data-testid="stream-progress"
            >
              <img
                src="/clawdia-micro.webp"
                alt=""
                width="16"
                height="16"
                class="h-4 w-4 shrink-0 select-none"
              >
              <span class="animate-pulse motion-reduce:animate-none">{{ streamProgressLabel }}</span>
              <span
                class="text-sm tabular-nums"
                aria-hidden="true"
              >{{ streamProgressElapsed }}</span>
            </div>
            <ChatBrowserSetupBar
              v-if="streaming && browserSetupTurnKey && browserSetup?.active"
              :setup="browserSetup"
            />
            <!-- Messages waiting behind the running turn, in the order they run; each renders as a turn when it drains. -->
            <ChatQueuedBubble
              v-for="queued in queuedBubbles"
              :key="queued.key"
              :text="queued.text"
              :attachment-names="queued.attachmentNames"
              :status="queued.status"
              :paused="queued.paused"
              :sending="queued.sending"
              :included="includedOf(queued)"
              :agent-id="effectiveDisplayAgentId"
            />
          </div>
          <!-- M1-52: the outline's jump target, held a moment and faded; after the content column, as the button below.
               Painted under the rows (-z-1 in the list's isolated stack), so a user bubble inside it keeps its own fill. -->
          <div
            v-if="outlineHighlight"
            data-testid="chat-jump-highlight"
            aria-hidden="true"
            class="pointer-events-none absolute -z-1 rounded-2xl bg-emerald-500/10 ring-1 ring-emerald-600/50 dark:ring-emerald-500/50
                   transition-opacity duration-[1500ms] ease-out motion-reduce:transition-none"
            :class="outlineHighlight.fading ? 'opacity-0' : 'opacity-100'"
            :style="{ top: `${outlineHighlight.top}px`, left: `${outlineHighlight.left}px`, width: `${outlineHighlight.width}px`, height: `${outlineHighlight.height}px` }"
          />
          <!--
          Shown only while the reader has scrolled up, at the list's visible bottom above whatever is docked under the
          list. It stays after the content column: useChatScroll observes the list's first child.
        -->
          <ScrollJumpButton
            v-if="scrolledAway"
            direction="down"
            data-testid="chat-jump-latest"
            @click="jumpToLatest"
          >
            Jump to latest
          </ScrollJumpButton>
        </div>
      </template>
      <template #dock>
        <!--
          One stack above the composer (D21), capped at half the viewport and free to shrink below that, so the composer
          stays on screen: the oldest waiting question first, one at a time.
        -->
        <div
          v-if="dockQuestion"
          ref="dockEl"
          data-testid="chat-question-dock"
          :data-fit="dockFitMode"
          class="flex flex-col min-h-0 overflow-y-auto overscroll-contain"
          :class="dockFit.short ? 'pt-2' : 'max-h-[50dvh]'"
          :style="dockStyle"
        >
          <McpElicitationForm
            v-if="dockElicitation"
            ref="elicitationRef"
            :key="dockElicitation.id"
            :elicitation="dockElicitation"
            @floor="questionFloor = $event"
            @clearance="questionClearance = $event"
            @done="dropMcpElicitation"
          />
          <SelfEditApprovalPrompt
            v-else-if="dockPrompt"
            ref="promptRef"
            :key="dockPrompt.id"
            :request="dockPrompt"
            :request-count="questionDock.turnCount(dockPrompt)"
            @floor="questionFloor = $event"
            @done="dropJclawEdit"
          />
        </div>
      </template>
      <template #composer>
        <!-- Short mode: the question takes the message box's place until it is answered; the draft stays in it (D21). -->
        <div
          v-show="!dockFit.short"
          ref="composerEl"
          data-testid="chat-composer"
          class="px-4 py-3 relative mx-auto w-full max-w-3xl"
        >
          <!-- JCLAW-114 / JCLAW-1071: completion popup, anchored above the form.
             Rendered outside the form so the form's overflow-hidden needed for
             rounded borders does not clip the popup. The wrapper uses ARIA
             listbox semantics because no native HTML element covers the WAI ARIA
             combobox plus listbox pattern for typeahead pickers; the label comes
             from the active source so it names what is actually being picked.
             max-h fits the full command menu (10 rows) without scrolling; the
             model source runs to dozens of rows and still scrolls. -->
          <div
            v-if="completer.open.value"
            data-testid="composer-completer"
            class="absolute left-4 right-4 bottom-full mb-1 z-10
                 bg-surface-elevated border border-border rounded-md shadow-lg
                 max-h-80 overflow-y-auto"
            role="listbox"
            :aria-label="completer.ariaLabel.value"
          >
            <!-- Each row uses ARIA option semantics inside the parent listbox; the native HTML option element only works inside select. aria-selected is dynamically bound via the Vue colon shorthand, which Sonar's static analyser does not resolve. -->
            <button
              v-for="(opt, idx) in completer.options.value"
              :key="opt.value || opt.detail"
              type="button"
              :disabled="opt.disabled"
              :class="[
                opt.disabled
                  ? 'text-fg-muted italic cursor-default'
                  : idx === completer.highlightedIndex.value
                    ? 'bg-muted text-fg-strong'
                    : 'text-fg-default hover:bg-muted/50',
              ]"
              class="flex w-full items-baseline gap-2 text-left px-3 py-1.5 text-xs transition-colors"
              :aria-selected="!opt.disabled && idx === completer.highlightedIndex.value"
              role="option"
              @mousedown.prevent="pickAutocomplete(opt)"
            >
              <!-- Status rows carry only `detail`; every real option renders its
                 label, falling back to the raw value (the model source has no
                 separate label — the provider/model id is the whole row). -->
              <span
                v-if="!opt.disabled"
                :class="opt.prose ? 'flex-1 truncate' : 'font-mono'"
              >{{ opt.label ?? opt.value }}</span>
              <!-- Description truncates rather than wrapping: a wrapped row would
                 shift every row below it as the filter narrows. -->
              <span
                v-if="opt.detail"
                class="text-fg-muted"
                :class="opt.prose ? 'shrink-0' : 'truncate'"
              >{{ opt.detail }}</span>
            </button>
          </div>
          <!--
          JCLAW-25: drop/paste handlers on the composer form are the
          standard chat-composer pattern (Slack, Discord, ChatGPT all do
          this). Keyboard users retain paste via Ctrl/Cmd+V, which is a
          first-class native handler on the textarea inside, so the a11y
          loss is minimal.
        -->
          <!--
          Composer card — traced from Unsloth Studio via devtools.
          rounded-[22px] (their rounded-3xl), 1px border in #2e3035
          (neutral-700 at 50% opacity) in dark mode.

          Shadow differs by theme:
          - light: three-layer stacked drop shadow at 4–5% alpha,
            matching Unsloth's composer — tight edge line (0 1px 2px
            .04), mid cushion (0 6px 14px .05), diffuse lift (0 18px
            40px .05). Reads as a soft float, not a dark halo.
          - dark: single 0 4px 16px at 30% alpha (#0000004d), the
            same value used by the login/setup-password cards. Below
            ~25% alpha, black shadows vanish against #222427 — this
            is the "elevated card" token across the auth pages.
        -->
          <ChatCompactionCard
            v-if="compaction"
            :card="compaction"
          />
          <ChatTrimNotice
            v-if="contextTrim"
            :dropped="contextTrim"
          />
          <ChatQueueFullNotice
            v-if="queueFull"
            :limit="queueLimit"
          />
          <!--
            No focus border: the caret is a text field's focus cue (WCAG 2.4.7), and the page keeps focus here, so a border
            would be the box's resting look. In dark, a shadow barely darkens the near-black page: the sidebar's edge lifts it.
          -->
          <!-- eslint-disable-next-line vuejs-accessibility/no-static-element-interactions -->
          <form
            ref="composerForm"
            data-tour="chat-composer"
            class="@container/composer bg-surface-elevated border border-neutral-200 dark:border-fg-muted/40 rounded-[22px]
                 shadow-[0_4px_16px_#0000001a]
                 dark:shadow-[0_8px_24px_#00000080]
                 overflow-hidden"
            @submit.prevent="sendMessage"
            @drop.prevent="handleDrop"
            @dragover.prevent
            @paste="handlePaste"
          >
            <div
              v-if="pendingQuote || attachedFiles.length || attachError || overrideError || actionError"
              class="px-3 pt-2.5 pb-1 flex flex-wrap gap-1.5"
            >
              <div
                v-if="pendingQuote"
                data-testid="reply-quote"
                class="basis-full flex items-start gap-2 px-2 py-1.5 bg-muted border-l-2 border-input rounded text-xs text-fg-primary"
              >
                <ArrowUturnLeftIcon
                  class="w-3.5 h-3.5 mt-0.5 text-fg-muted shrink-0"
                  aria-hidden="true"
                />
                <div class="min-w-0 flex-1">
                  <div class="font-medium text-fg-muted">
                    {{ QUOTE_KIND_LABELS[pendingQuote.kind] }}
                  </div>
                  <div class="line-clamp-2 whitespace-pre-wrap break-words">
                    {{ pendingQuote.text }}
                  </div>
                </div>
                <button
                  type="button"
                  class="-m-1.5 p-1.5 text-fg-muted hover:text-fg-strong transition-colors"
                  title="Cancel reply"
                  data-testid="reply-quote-dismiss"
                  @click="pendingQuote = null"
                >
                  <XMarkIcon
                    class="w-3 h-3"
                    aria-hidden="true"
                  />
                </button>
              </div>
              <span
                v-for="(f, idx) in attachedFiles"
                :key="`${f.name}-${idx}`"
                class="inline-flex items-center gap-1.5 px-2 py-1 bg-muted border border-input rounded text-xs text-fg-primary"
              >
                <img
                  v-if="attachmentPreviews.get(f)"
                  :src="attachmentPreviews.get(f)"
                  :alt="f.name"
                  class="w-6 h-6 object-cover rounded-sm shrink-0"
                >
                <PaperClipIcon
                  v-else
                  class="w-3 h-3 text-fg-muted shrink-0"
                  aria-hidden="true"
                />
                <span
                  class="truncate max-w-[140px]"
                  :title="f.name"
                >{{ f.name }}</span>
                <span class="text-fg-muted">{{ formatAttachmentSize(f.size) }}</span>
                <button
                  type="button"
                  class="-my-1.5 -mr-1.5 -ml-1 p-1.5 text-fg-muted hover:text-fg-strong transition-colors"
                  title="Remove"
                  @click="removeAttachment(idx)"
                >
                  <XMarkIcon
                    class="w-3 h-3"
                    aria-hidden="true"
                  />
                </button>
              </span>
              <span
                v-if="overrideError"
                data-testid="override-error"
                class="inline-flex items-center gap-1.5 px-2 py-1 bg-red-50 dark:bg-red-900/30 border border-red-200 dark:border-red-800/50 rounded text-xs text-red-700 dark:text-red-300"
              >
                <span>{{ overrideError }}</span>
                <button
                  type="button"
                  class="-m-1.5 p-1.5 text-red-700 dark:text-red-400/70 hover:text-red-800 dark:hover:text-red-200 transition-colors"
                  title="Dismiss"
                  @click="overrideError = null"
                >
                  <XMarkIcon
                    class="w-3 h-3"
                    aria-hidden="true"
                  />
                </button>
              </span>
              <span
                v-if="actionError"
                data-testid="action-error"
                class="inline-flex items-center gap-1.5 px-2 py-1 bg-red-50 dark:bg-red-900/30 border border-red-200 dark:border-red-800/50 rounded text-xs text-red-700 dark:text-red-300"
              >
                <span>{{ actionError }}</span>
                <button
                  type="button"
                  class="-m-1.5 p-1.5 text-red-700 dark:text-red-400/70 hover:text-red-800 dark:hover:text-red-200 transition-colors"
                  title="Dismiss"
                  @click="actionError = null"
                >
                  <XMarkIcon
                    class="w-3 h-3"
                    aria-hidden="true"
                  />
                </button>
              </span>
              <span
                v-if="attachError"
                class="inline-flex items-center gap-1.5 px-2 py-1 bg-red-50 dark:bg-red-900/30 border border-red-200 dark:border-red-800/50 rounded text-xs text-red-700 dark:text-red-300"
              >
                <span>{{ attachError }}</span>
                <button
                  type="button"
                  class="-m-1.5 p-1.5 text-red-700 dark:text-red-400/70 hover:text-red-800 dark:hover:text-red-200 transition-colors"
                  title="Dismiss"
                  @click="attachError = null"
                >
                  <XMarkIcon
                    class="w-3 h-3"
                    aria-hidden="true"
                  />
                </button>
              </span>
            </div>
            <textarea
              id="chat-message-input"
              ref="chatInput"
              v-model="input"
              :placeholder="subagentTranscript
                ? 'Subagent transcripts are read-only'
                : sideReadOnly ? 'A service agent\'s side conversations are read-only' : 'Send a message...'"
              :disabled="!!subagentTranscript || sideReadOnly"
              rows="1"
              aria-label="Message input"
              class="w-full px-4 pt-4 pb-6 bg-transparent text-sm text-fg-strong
                   placeholder-fg-muted focus:outline-hidden resize-none overflow-y-auto overflow-x-hidden
                   disabled:cursor-not-allowed"
              @keydown.enter.exact="onInputEnter"
              @keydown.down="onInputKeydown"
              @keydown.up="onInputKeydown"
              @keydown.tab="onInputKeydown"
              @keydown.esc="onInputKeydown"
              @input="autoResize"
            />
            <input
              id="chat-file-upload"
              ref="fileInput"
              type="file"
              multiple
              aria-label="Upload files"
              class="hidden"
              @change="handleFileUpload"
            >
            <div
              class="grid grid-cols-[1fr_auto_1fr] items-center gap-2 px-2 pb-2"
              :class="interruptsChipCrowded ? '@max-[30rem]/composer:grid-cols-[auto_1fr_auto]' : ''"
            >
              <div class="flex items-center gap-1.5 flex-wrap">
                <button
                  type="button"
                  class="inline-flex items-center justify-center w-8 h-8 rounded-full border border-border text-fg-muted hover:text-fg-strong hover:bg-muted transition-colors"
                  title="Attach file"
                  @click="triggerFileUpload"
                >
                  <!--
                  Lucide-style paperclip — parity with Unsloth's attach
                  affordance. The rounded border + bg-muted hover give a
                  subtle, pressable surface.
                -->
                  <PaperClipIcon
                    class="w-4 h-4"
                    aria-hidden="true"
                  />
                </button>
                <!--
                  Voice recorder — same affordance shape as the paperclip
                  (round 32x32, neutral border) so the row reads as a row of
                  attach-type actions. Always visible, parallel to the
                  paperclip: the audio-capability gate fires at click time,
                  not as a v-if, so the button disappearing can't surprise a
                  user who just swapped models. While recording, the icon
                  swaps to solid red and pulses so the operator can see from
                  across the room that the mic is hot.
                -->
                <button
                  type="button"
                  class="inline-flex items-center justify-center w-8 h-8 rounded-full border transition-colors"
                  :class="isRecording
                    ? 'border-red-500 text-red-700 dark:text-red-400 bg-red-500/10 animate-pulse'
                    : 'border-border text-fg-muted hover:text-fg-strong hover:bg-muted'"
                  :title="isRecording ? 'Stop recording' : 'Record voice'"
                  :aria-pressed="isRecording"
                  @click="toggleRecording"
                >
                  <component
                    :is="isRecording ? MicrophoneIconSolid : MicrophoneIcon"
                    class="w-4 h-4"
                    aria-hidden="true"
                  />
                </button>
                <!--
                  Voice mode (JCLAW-791): a live spoken conversation with the
                  agent — separate from "Record voice" above, which attaches an
                  audio clip. Opens the voice overlay for the current agent.
                -->
                <button
                  type="button"
                  class="inline-flex items-center justify-center w-8 h-8 rounded-full border border-border text-fg-muted hover:text-fg-strong hover:bg-muted transition-colors"
                  title="Voice mode — talk with the agent"
                  aria-label="Start voice mode"
                  @click="voiceModeActive = true"
                >
                  <IconVoiceWaveform class="w-4 h-4" />
                </button>
              </div>
              <!--
                Model-capability toggles. Unsloth-style rounded-full pills:
                when active the pill paints in the capability colour; inactive
                pills stay outlined neutral. Visible only when the model
                advertises the capability. Think flips thinkingMode null ↔
                remembered level; the media pills only inform.
                Grouped in the row's center track; the 1fr side tracks keep
                this group anchored to the container midpoint regardless of
                how many capability pills render.
              -->
              <div class="flex items-center gap-1.5 flex-wrap justify-self-center">
                <button
                  v-if="thinkingSupported"
                  ref="thinkPillRef"
                  type="button"
                  class="inline-flex items-center gap-1.5 px-3 h-8 rounded-full text-xs font-medium transition-colors"
                  :class="[
                    thinkingLock.locked
                      ? `bg-emerald-700/30 text-emerald-800 dark:text-emerald-300 ${thinkingPillInert ? 'cursor-not-allowed' : 'cursor-default'}`
                      : (thinkingActive
                        ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-400 hover:bg-emerald-500/25 hover:text-emerald-800 dark:hover:text-emerald-400'
                        : 'border border-border text-fg-muted hover:text-fg-strong hover:bg-muted'),
                  ]"
                  :aria-disabled="thinkingPillInert"
                  :aria-haspopup="thinkingActive && thinkingLevels.length > 1 ? 'menu' : undefined"
                  :aria-expanded="thinkingMenuOpen"
                  :title="thinkingPillTitle"
                  @click="toggleThinkingPill"
                  @mouseenter="openThinkingMenu"
                  @mouseleave="scheduleCloseThinkingMenu"
                  @focus="openThinkingMenu"
                  @blur="scheduleCloseThinkingMenu"
                >
                  <component
                    :is="thinkingLock.locked ? LightBulbIconSolid : LightBulbIcon"
                    class="w-3.5 h-3.5"
                    aria-hidden="true"
                  />
                  Think
                </button>
                <!--
                  Vision, Audio and Video pills: what the model takes, and only
                  informational, as an agent's switches are changed on the
                  Agents page. A pill whose switch is off there shows off: the
                  agent's model is not sent that input, whatever it accepts
                  (JF-1165). Images, audio and video are accepted on any model,
                  so none of these gates an upload.
                -->
                <span
                  v-if="visionSupported"
                  class="inline-flex items-center gap-1.5 px-3 h-8 rounded-full text-xs font-medium cursor-default"
                  :class="visionSwitchedOff ? MEDIA_PILL_OFF_CLS : 'bg-sky-500/15 text-sky-700 dark:text-sky-400'"
                  :title="visionSwitchedOff
                    ? 'Vision is off for this agent: its model is not sent pictures, as if it had no vision. Change it on the Agents page.'
                    : 'This model accepts image inputs natively. Other models receive a generated text description.'"
                >
                  <component
                    :is="visionSwitchedOff ? EyeSlashIcon : EyeIcon"
                    class="w-3.5 h-3.5"
                    aria-hidden="true"
                  />
                  Vision<span
                    v-if="visionSwitchedOff"
                    class="sr-only"
                  >: off for this agent</span>
                </span>
                <span
                  v-if="audioSupported"
                  class="inline-flex items-center gap-1.5 px-3 h-8 rounded-full text-xs font-medium cursor-default"
                  :class="audioSwitchedOff ? MEDIA_PILL_OFF_CLS : 'bg-amber-500/15 text-amber-800 dark:text-amber-400'"
                  :title="audioSwitchedOff
                    ? 'Audio is off for this agent: its model is not sent voice notes or audio files, as if it had no audio. Change it on the Agents page.'
                    : 'This model handles audio natively. Voice notes pass through directly; non-audio models receive a transcript.'"
                >
                  <component
                    :is="audioSwitchedOff ? SpeakerXMarkIcon : SpeakerWaveIcon"
                    class="w-3.5 h-3.5"
                    aria-hidden="true"
                  />
                  Audio<span
                    v-if="audioSwitchedOff"
                    class="sr-only"
                  >: off for this agent</span>
                </span>
                <span
                  v-if="videoSupported"
                  class="inline-flex items-center gap-1.5 px-3 h-8 rounded-full text-xs font-medium cursor-default"
                  :class="videoSwitchedOff ? MEDIA_PILL_OFF_CLS : 'bg-purple-500/15 text-purple-700 dark:text-purple-400'"
                  :title="videoSwitchedOff
                    ? 'Video is off for this agent: its model is not sent videos, as if it had no video. Change it on the Agents page.'
                    : 'This model accepts video natively. Other models route to the dedicated video model, then to frames or a captioned summary.'"
                >
                  <component
                    :is="videoSwitchedOff ? VideoCameraSlashIcon : FilmIcon"
                    class="w-3.5 h-3.5"
                    aria-hidden="true"
                  />
                  Video<span
                    v-if="videoSwitchedOff"
                    class="sr-only"
                  >: off for this agent</span>
                </span>
                <ChatShellTip
                  v-if="interruptsChip"
                  text="Always interrupt is on: each message you send stops the reply and runs at once. Click to change it."
                  content-class="w-60"
                  :clear-of="composerForm"
                >
                  <button
                    id="chat-interrupts-chip"
                    type="button"
                    data-testid="chat-interrupts-chip"
                    aria-label="Interrupts: Always interrupt is on. Show the queue."
                    class="inline-flex items-center justify-center gap-1 h-7 px-2.5 rounded-full border border-amber-600/60 dark:border-amber-400/40 bg-amber-500/10
                           text-xs font-medium text-warning hover:bg-amber-500/20 hover:text-amber-800 dark:hover:text-amber-300 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
                    :class="interruptsChipCrowded ? '@max-[28.5rem]/composer:w-7 @max-[28.5rem]/composer:px-0' : ''"
                    @click="showAlwaysInterrupt"
                  >
                    <BoltIcon
                      class="w-3.5 h-3.5"
                      aria-hidden="true"
                    />
                    <span :class="interruptsChipCrowded ? '@max-[28.5rem]/composer:hidden' : ''">Interrupts</span>
                  </button>
                </ChatShellTip>
              </div>
              <div class="flex items-center gap-1 justify-self-end">
                <button
                  type="button"
                  class="p-1.5 text-fg-muted hover:text-fg-strong transition-colors"
                  title="New conversation"
                  @click="newChat"
                >
                  <!--
                  Square-with-pencil "edit/compose" glyph (Heroicons
                  PencilSquareIcon) — same semantic as Unsloth's "new chat"
                  button. Reads as "start a new conversation" without
                  needing the tooltip.
                -->
                  <PencilSquareIcon
                    class="w-4 h-4"
                    aria-hidden="true"
                  />
                </button>
                <button
                  type="button"
                  :disabled="!displayMessages.length"
                  class="p-1.5 text-fg-muted hover:text-fg-strong disabled:text-neutral-300 dark:disabled:text-neutral-700 transition-colors"
                  title="Export as Markdown"
                  @click="exportConversation"
                >
                  <ArrowDownTrayIcon
                    class="w-4 h-4"
                    aria-hidden="true"
                  />
                </button>
                <!-- Only for a turn the server can stop (JF-202); Send stays beside it, and a message sent mid-turn waits in line. -->
                <button
                  v-if="streaming && stoppable"
                  type="button"
                  data-testid="chat-stop"
                  class="inline-flex items-center gap-1 p-1.5 text-red-700 dark:text-red-400 hover:text-red-800 dark:hover:text-red-400 transition-colors"
                  :title="stopLabel"
                  :aria-label="stopLabel"
                  @click="stopStreaming"
                >
                  <StopIconSolid
                    class="w-5 h-5 shrink-0"
                    aria-hidden="true"
                  />
                  <span
                    v-if="stopDrops"
                    class="text-xs font-medium whitespace-nowrap"
                  >{{ stopLabel }}</span>
                </button>
                <button
                  type="submit"
                  :disabled="(!input.trim() && !attachedFiles.length) || completer.blocksSend.value || sideReadOnly || openingId !== null"
                  class="p-1.5 transition-colors
                         enabled:text-emerald-700 dark:enabled:text-emerald-400 enabled:hover:text-emerald-700 dark:enabled:hover:text-emerald-300
                         disabled:text-neutral-300 dark:disabled:text-neutral-700 disabled:cursor-not-allowed"
                  :title="completer.blocksSend.value ? 'Pick a prompt to insert' : 'Send'"
                >
                  <PaperAirplaneIcon
                    class="w-5 h-5 -rotate-45"
                    aria-hidden="true"
                  />
                </button>
              </div>
            </div>
          </form>
          <!--
            Reasoning-level picker for the Think pill. Teleported to <body>
            because the composer <form> above has overflow-hidden (needed for
            its rounded-[22px] border) which would otherwise clip the upward-
            growing menu — z-index alone can't escape an overflow:hidden
            ancestor. With Teleport the menu becomes a viewport-anchored
            floater positioned via thinkingMenuStyle (computed from the Think
            button's bounding rect on open + scroll/resize).
          -->
          <Teleport to="body">
            <Transition
              enter-active-class="transition duration-100"
              enter-from-class="opacity-0 translate-y-1"
              enter-to-class="opacity-100 translate-y-0"
              leave-active-class="transition duration-75"
              leave-from-class="opacity-100 translate-y-0"
              leave-to-class="opacity-0 translate-y-1"
            >
              <div
                v-if="thinkingMenuOpen && thinkingActive && thinkingLevels.length > 1"
                role="menu"
                tabindex="-1"
                class="fixed flex flex-col bg-surface-elevated border border-border rounded-lg shadow-lg overflow-hidden z-50 min-w-24"
                :style="thinkingMenuStyle"
                @mouseenter="openThinkingMenu"
                @mouseleave="scheduleCloseThinkingMenu"
                @focusin="openThinkingMenu"
                @focusout="scheduleCloseThinkingMenu"
              >
                <button
                  v-for="level in thinkingLevels"
                  :key="level"
                  role="menuitem"
                  type="button"
                  class="px-3 py-1.5 text-xs font-medium text-left whitespace-nowrap transition-colors"
                  :class="currentThinkingLevel === level
                    ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-400 hover:bg-emerald-500/25'
                    : 'text-fg-muted hover:text-fg-strong hover:bg-muted'"
                  @click="setThinkingLevel(level)"
                >
                  {{ level.charAt(0).toUpperCase() + level.slice(1) }}
                </button>
              </div>
            </Transition>
          </Teleport>
          <p
            v-if="!isEmptyChat"
            class="mt-1.5 text-center text-xs text-fg-muted"
          >
            LLMs can make mistakes. Double-check all responses.
          </p>
        </div>
        <!-- Bottom spacer: mirror of the top spacer, so the composer
             lands at vertical center of the body during the empty
             state rather than just being pushed down from the top.
             No transition — the reflow is instant by design (see the
             note on the top spacer). -->
        <div
          class="shrink-0 basis-0"
          :style="{ flexGrow: isEmptyChat ? 1 : 0 }"
          aria-hidden="true"
        />
      </template>
      <template #outline="{ mode }">
        <ChatOutline
          v-if="outlineShown"
          :mode="mode"
          :outline="outlineData"
          :loading="outlineLoading"
          :current-id="outlineCurrentId"
          :current-group="outlineCurrentGroup"
          :folded="outlineFolded"
          :running="outlineRunning"
          @jump="jumpToPrompt($event, mode)"
          @heading="jumpToGroup($event, mode)"
          @fold="setOutlineFolded"
          @start="jumpToStart(mode)"
          @end="jumpToEnd(mode)"
        />
      </template>
      <template #outlineSlim>
        <ChatOutlineSlim
          v-if="outlineShown"
          :outline="outlineData"
          :current-id="outlineCurrentId"
          :current-group="outlineCurrentGroup"
          :running="outlineRunning"
          @heading="jumpToGroup"
          @start="jumpToStart"
          @end="jumpToEnd"
        />
      </template>
      <template #rail="{ mode }">
        <ChatRail :mode="mode">
          <template #checklist>
            <Transition
              leave-active-class="motion-safe:transition-opacity motion-safe:duration-150"
              leave-to-class="opacity-0"
            >
              <ChatChecklistSection
                v-if="checklistItems"
                :items="checklistItems"
                :running="checklistRunning"
                :finished-at="checklistFinishedAt"
                :changes="checklistChanges"
                :arrived-while-hidden="checklistChangedWhileHidden"
                @leave="checklistLeave"
              />
            </Transition>
          </template>
          <template #queue>
            <ChatQueueSection
              v-if="selectedConvoId != null && queueIsOperators"
              :actions="queueActions"
              :running="queueRunning"
              :limit="queueLimit"
              :timezone="queueTimezone"
              :arrivals="queueArrivals + sides.arrivals.value"
              :answered="queueAnswered"
              :interrupted="queueInterrupted"
              :reveal-interrupt="queueRevealInterrupt"
              :reveal-side="sideRevealTick"
              @revealed="queueRevealInterrupt = false"
            >
              <template #side>
                <ChatQueueSideList
                  :sides="sides.sides.value"
                  :note="sides.note.value"
                  :reveal-id="sides.revealId.value"
                  :timezone="queueTimezone"
                  :notes="sides.notes.value"
                  :read-only-reason="serviceAgent ? SERVICE_AGENT_SIDES : null"
                  @revealed="sides.revealed()"
                  @include="sides.include($event)"
                  @move="(side, where) => sides.move(side, where)"
                />
              </template>
            </ChatQueueSection>
            <ChatQueueChannelSection
              v-else-if="selectedConvoId != null && queueIsReadOnly && queueChannel"
              :actions="queueActions"
              :channel="queueChannel"
              :bot="queueBot"
              :running="queueRunning"
              :timezone="queueTimezone"
              :arrivals="queueArrivals"
            />
          </template>
          <template #btw>
            <ChatBtwSection
              v-if="btw.entries.value.length"
              :entries="btw.entries.value"
              :limit="btw.limit.value"
              :agent-id="selectedAgentId"
              :reveal-key="btw.revealKey.value"
              :arrivals="btw.arrivals.value"
              :continue-refusal="btwContinueRefusal"
              :read-only="serviceAgent"
              @dismiss="btw.dismiss()"
              @retry="btw.retry"
              @continue="continueBtw"
              @revealed="btw.revealed()"
            />
          </template>
          <template #background>
            <ChatBackgroundSection
              v-if="selectedConvoId != null && backgroundWork.loadedFor.value === selectedConvoId && backgroundShown"
              :work="backgroundWork"
              :conversation-id="selectedConvoId"
            />
          </template>
        </ChatRail>
      </template>
    </ChatShell>
    <ChatVoiceOverlay
      v-if="voiceModeActive && selectedAgentId != null"
      :agent-id="selectedAgentId!"
      :waiting="voiceWaiting"
      @close="voiceModeActive = false"
    />
  </div>
</template>
