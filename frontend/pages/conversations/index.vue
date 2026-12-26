<script setup lang="ts">
import type { Agent, Conversation, ConversationGroup, ConversationTagCount, Message } from '~/types/api'
import type { Filter, ValueSuggestion } from '~/components/FilterBar.vue'
import { h } from 'vue'
import type { SortingState } from '@tanstack/vue-table'
import type { DataTableColumn } from '~/utils/data-table'
import { fetchConversationMessages } from '~/utils/conversation-messages'
import { steeredOf, wordsOf } from '~/utils/steered-message'
import { includedLabel, includedOf } from '~/utils/included-answer'
import { agentIdForFilter } from '~/utils/agent-filter'
import { normalizeTag } from '~/utils/conversation-tags'
import ConversationTags from '~/components/ConversationTags.vue'
import ConversationRunningBadge from '~/components/ConversationRunningBadge.vue'
import ConversationBackgroundBadge from '~/components/ConversationBackgroundBadge.vue'
import ConversationWaitingBadge from '~/components/ConversationWaitingBadge.vue'
import {
  ChatBubbleLeftRightIcon,
  ChevronRightIcon,
  LinkIcon,
  ListBulletIcon,
  PencilSquareIcon,
  StarIcon as StarOutlineIcon,
  TagIcon,
} from '@heroicons/vue/24/outline'
import { StarIcon as StarSolidIcon } from '@heroicons/vue/24/solid'

const { confirm } = useConfirm()

// The list, or the linked groups above a paged Not linked list. Kept in the URL (?view=groups, the list omitted) as
// Tasks keeps its view, so a refresh or a shared link opens the same one.
type View = 'list' | 'groups'
const route = useRoute()
const router = useRouter()
const view = computed<View>({
  get() {
    return route.query.view === 'groups' ? 'groups' : 'list'
  },
  set(v: View) {
    router.replace({ query: { ...route.query, view: v === 'list' ? undefined : v } }).catch(() => {})
  },
})
const VIEWS = [
  { id: 'list', label: 'List', icon: ListBulletIcon },
  { id: 'groups', label: 'Linked groups', icon: LinkIcon },
] as const

const groups = ref<ConversationGroup[]>([])
const groupsLoading = ref(false)
const groupsError = ref<ReturnType<typeof apiErrorDetails> | null>(null)
// A group is open unless collapsed; keyed by its lowest member id, which a refetch keeps.
const collapsedGroups = ref<Set<number>>(new Set())

const conversations = ref<Conversation[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = 20
const loading = ref(false)
// Why the list did not load, rendered above the table; null once a load succeeds.
const listError = ref<ReturnType<typeof apiErrorDetails> | null>(null)

// Pinned conversations live above the paginated list and never inside it — the
// two loads ask the same endpoint for disjoint halves (pinned=true / false), so
// "Showing X-Y of N" keeps describing exactly the rows in the table below it.
// Mirrors ConversationService.MAX_PINNED, which is what the pin PUT enforces.
const MAX_PINNED = 10
const pinnedConversations = ref<Conversation[]>([])

// Running conversations live above Pinned, and neither Pinned nor the paginated list holds one: every load asks for its
// own half (active=true / false), so a turn (JF-1189) or background work (JF-1193) starting or ending moves its row.
const RUNNING_LIMIT = 500 // the list endpoint's largest page
const runningConversations = ref<Conversation[]>([])
// The groups view draws no Running section, but reads its unlinked half without drawing it, so Not linked can count the
// rows waiting on the operator on every page (D13).
const unlinkedActive = ref<Conversation[]>([])

// Surfaces the pin cap's 409 (and any other failed row action) as a dismissible
// line rather than a silent no-op.
const actionNotice = ref<string | null>(null)
const { mutate } = useApiMutation()

// Id of the row whose Name cell is currently an input. Null = nothing is being
// renamed; only one row at a time.
const renamingId = ref<number | null>(null)

// Id of the row whose tag editor is open; one row at a time, like renaming.
const taggingId = ref<number | null>(null)

// Active filters from FilterBar — maps filter keys to API params
const activeFilters = ref<Filter[]>([])

// Server-side sort state (JCLAW parity with Memory/Subagents). DataTable runs
// in manualSorting mode and emits the new state on a header click; we map it to
// the sort/dir query params in load(). Empty → the server's recency default.
const sortState = ref<SortingState>([])

const { data: agentList } = await useFetch<Agent[]>('/api/agents', { default: () => [] })

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / pageSize)))
const rangeStart = computed(() => total.value === 0 ? 0 : (page.value - 1) * pageSize + 1)
const rangeEnd = computed(() => Math.min(page.value * pageSize, total.value))

// True when the user has never started a conversation (zero rows AND no
// active filters). Drives the welcome-style empty state — table chrome,
// FilterBar, and Delete buttons are all hidden so the page feels like a
// first-time landing instead of a data view with no data. When filters
// are active we keep the chrome so the user can adjust them — "no
// matching conversations" is a different mental model from "no
// conversations at all".
const hasNoData = computed(() =>
  !loading.value && !listError.value && total.value === 0 && !pinnedConversations.value.length
  && !runningConversations.value.length
  && !groupsLoading.value && !groups.value.length && activeFilters.value.length === 0,
)

function getFilterValue(key: string): string {
  return activeFilters.value.find(f => f.key === key)?.value ?? ''
}

/** The tags the list is filtered by, normalized and each once; a conversation must carry them all. */
function filteredTags(): string[] {
  return [...new Set(activeFilters.value.filter(f => f.key === 'tag').map(f => normalizeTag(f.value)))].filter(Boolean)
}

const filterAgentId = computed(() => {
  const agent = getFilterValue('agent')
  return agent ? agentIdForFilter(agent, agentList.value) : undefined
})

/**
 * Read a boolean filter chip. FilterBar values are always strings, so
 * `starred:false` would otherwise read as truthy and silently narrow to the
 * opposite set. Undefined means the chip is absent — no constraint at all.
 */
function getFilterFlag(key: string): boolean | undefined {
  const raw = getFilterValue(key)
  if (!raw) return undefined
  return ['true', '1', 'yes', 'on'].includes(raw.toLowerCase())
}

/**
 * The filter + sort half of a list query, shared by the paginated list and the
 * pinned section so a filter can never apply to one and not the other. Each
 * caller adds its own paging and its own `pinned` half.
 */
function filterParams(): URLSearchParams {
  const params = new URLSearchParams()
  const name = getFilterValue('name')
  const channel = getFilterValue('channel')
  const peer = getFilterValue('peer')
  // JCLAW-304: q is the new FTS keyword key. Backend intersects the
  // matching message conversation ids with the other equality filters.
  const q = getFilterValue('q')
  if (q) params.set('q', q)
  if (name) params.set('name', name)
  if (channel) params.set('channel', channel)
  if (filterAgentId.value != null) params.set('agentId', String(filterAgentId.value))
  if (peer) params.set('peer', peer)
  const starred = getFilterFlag('starred')
  if (starred !== undefined) params.set('starred', String(starred))
  const side = getFilterFlag('side')
  if (side !== undefined) params.set('side', String(side))
  for (const tag of filteredTags()) params.append('tag', tag)
  if (sortState.value.length) {
    params.set('sort', sortState.value[0]!.id)
    params.set('dir', sortState.value[0]!.desc ? 'desc' : 'asc')
  }
  return params
}

// Each section's load resolves true when the rows it leaves are this read's answer: false when it failed or a later
// read overtook it, so the rows are an older read's (see settle).
const listLoads = useLatestRequest()
/** `silent` keeps the rows on screen while they are read again, rather than the loading skeleton. */
async function load({ silent = false } = {}): Promise<boolean> {
  const request = listLoads.begin()
  if (filterAgentId.value === null) {
    conversations.value = []
    total.value = 0
    listError.value = null
    loading.value = false
    return true
  }
  if (!silent) loading.value = true
  try {
    const params = filterParams()
    params.set('limit', String(pageSize))
    params.set('offset', String((page.value - 1) * pageSize))
    // The groups view lists every conversation once: a linked one in its group, any other here, pinned, running or
    // not.
    if (view.value === 'groups') {
      params.set('linked', 'false')
    }
    else {
      params.set('pinned', 'false')
      params.set('active', 'false')
    }
    const res = await $fetch.raw<Conversation[]>(`/api/conversations?${params.toString()}`)
    if (!listLoads.isCurrent(request)) return false
    conversations.value = res._data ?? []
    const headerTotal = res.headers.get('x-total-count')
    total.value = headerTotal ? Number.parseInt(headerTotal, 10) : conversations.value.length
    listError.value = null
    return true
  }
  catch (e) {
    if (listLoads.isCurrent(request)) listError.value = apiErrorDetails(e)
    return false
  }
  finally {
    if (listLoads.isCurrent(request)) loading.value = false
  }
}

/**
 * Fetch the pinned section. A pinned row that doesn't match the active filter
 * isn't in the current result set, so showing it above one would misrepresent
 * the filter — hence the shared {@link filterParams}.
 */
const pinnedLoads = useLatestRequest()
async function loadPinned(): Promise<boolean> {
  const request = pinnedLoads.begin()
  if (filterAgentId.value === null || view.value === 'groups') {
    pinnedConversations.value = []
    return true
  }
  const params = filterParams()
  params.set('pinned', 'true')
  params.set('active', 'false')
  params.set('limit', String(MAX_PINNED))
  try {
    const rows = await $fetch<Conversation[]>(`/api/conversations?${params.toString()}`) ?? []
    if (!pinnedLoads.isCurrent(request)) return false
    pinnedConversations.value = rows
    return true
  }
  catch {
    // A failed pinned fetch must not blank the page the operator came for.
    if (pinnedLoads.isCurrent(request)) pinnedConversations.value = []
    return false
  }
}

/**
 * The Running section: every conversation the filters reach that a turn is running in or whose background work is going,
 * pinned or not. In the groups view, the unlinked ones alone, into {@link unlinkedActive}.
 */
const runningLoads = useLatestRequest()
async function loadRunning(): Promise<boolean> {
  const request = runningLoads.begin()
  const groupsView = view.value === 'groups'
  if (groupsView || filterAgentId.value === null) runningConversations.value = []
  if (!groupsView || filterAgentId.value === null) unlinkedActive.value = []
  if (filterAgentId.value === null) return true
  const params = filterParams()
  params.set('active', 'true')
  params.set('limit', String(RUNNING_LIMIT))
  if (groupsView) params.set('linked', 'false')
  try {
    const rows = await $fetch<Conversation[]>(`/api/conversations?${params.toString()}`) ?? []
    if (!runningLoads.isCurrent(request)) return false
    if (groupsView) unlinkedActive.value = rows
    else runningConversations.value = rows
    return true
  }
  catch {
    // The rows last read stay: the other sections leave running conversations out, so clearing them would hide them
    // from the page.
    return false
  }
}

/** The linked groups the filters reach; a group is answered whole when any member matches. */
const groupLoads = useLatestRequest()
async function loadGroups({ silent = false } = {}): Promise<boolean> {
  const request = groupLoads.begin()
  if (view.value !== 'groups' || filterAgentId.value === null) {
    groups.value = []
    groupsError.value = null
    groupsLoading.value = false
    return true
  }
  if (!silent) groupsLoading.value = true
  try {
    const rows = await $fetch<ConversationGroup[]>(`/api/conversations/groups?${filterParams().toString()}`)
    if (!groupLoads.isCurrent(request)) return false
    groups.value = rows ?? []
    groupsError.value = null
    return true
  }
  catch (e) {
    if (groupLoads.isCurrent(request)) {
      groups.value = []
      groupsError.value = apiErrorDetails(e)
    }
    return false
  }
  finally {
    if (groupLoads.isCurrent(request)) groupsLoading.value = false
  }
}

function groupKey(group: ConversationGroup): number {
  return Math.min(...group.conversations.map(c => c.id))
}

function toggleGroup(group: ConversationGroup) {
  const next = new Set(collapsedGroups.value)
  const key = groupKey(group)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  collapsedGroups.value = next
}

/**
 * Refetch every section — every mutation can move a row between them. A filter, sort or view change passes `newScope`;
 * a mutation passes the conversation it changed as `moved`, which the change may have taken out of the filter's reach.
 */
async function reload({ newScope = false, moved }: { newScope?: boolean, moved?: number } = {}) {
  if (newScope) readScope++
  if (moved !== undefined) movedSinceTaken.add(moved)
  await settle([load(), loadPinned(), loadRunning(), loadGroups()])
}

const isWaiting = (c: Conversation) => (c.questionsWaiting ?? 0) > 0
// The heading counts count conversations, not questions, as the mark does.
const runningWaiting = computed(() => runningConversations.value.filter(isWaiting).length)
function groupWaiting(group: ConversationGroup): number {
  return group.conversations.filter(isWaiting).length
}
const unlinkedWaitingText = computed(() => {
  const shown = new Set(conversations.value.map(c => c.id))
  const waiting = new Set([...unlinkedActive.value, ...conversations.value].filter(isWaiting).map(c => c.id))
  const elsewhere = [...waiting].filter(id => !shown.has(id)).length
  if (!elsewhere) return waiting.size ? `${waiting.size} waiting for you` : ''
  return elsewhere === waiting.size
    ? `${waiting.size} waiting for you, not on this page`
    : `${waiting.size} waiting for you, ${elsewhere} not on this page`
})

// The page's polite status says when a conversation gains or loses the mark while the page is open. It compares every
// row the page has read, drawn or not, before and after a live refresh, and only a live refresh speaks (D7). A filter,
// sort or view change starts a new scope, since it changes what the page reads, not what waits: the first set read in a
// scope is taken in silence. A page turn, and a star, pin, rename or tag reload, leave the set as it was, so the live
// refresh that a question's own event brings says what changed meanwhile.
const waitingAnnouncement = ref('')
const ANNOUNCE_REWRITE_MS = 150
let readScope = 0
let seenScope = -1
let waitingSeen = new Map<number, string>()
// True from a live refresh's reads until a set is taken: a reload that overtakes the refresh, or follows one that failed,
// lands in its place and says what it would have.
let liveRefreshUnsaid = false
// Rows a star, pin, rename or tag edit may have taken out of the filter's reach since the set was last taken: absent,
// such a row says nothing of whether it still waits. A live refresh can overtake the edit's reload, so they are kept
// until the next set is taken, not only for that reload.
const movedSinceTaken = new Set<number>()
let unspoken: string[] = []
let announceTimer: ReturnType<typeof setTimeout> | undefined

const comparisonOwed = () => readScope !== seenScope || liveRefreshUnsaid

/** Waits for a refresh's reads, then takes the waiting set if every one of them landed in the scope it began in. */
async function settle(reads: Array<Promise<boolean>>) {
  const scope = readScope
  const landed = (await Promise.all(reads)).every(Boolean)
  // A failed or overtaken read leaves an older read's rows, or none, and a refresh begun before a scope change read the
  // old scope: compared, either would say a question that still waits no longer does. The next live refresh that lands
  // compares against the last set taken.
  if (landed && scope === readScope && comparisonOwed()) noteWaiting(scope)
}

function noteWaiting(scope: number) {
  const rows = [...runningConversations.value, ...pinnedConversations.value, ...conversations.value,
    ...groups.value.flatMap(g => g.conversations), ...unlinkedActive.value]
  const read = new Set(rows.map(c => c.id))
  const now = new Map(rows.filter(isWaiting).map(c => [c.id, c.preview || 'Untitled'] as const))
  const left = [...waitingSeen].filter(([id]) => !now.has(id) && (read.has(id) || !movedSinceTaken.has(id)))
  const arrived = [...now].filter(([id]) => !waitingSeen.has(id))
  waitingSeen = now
  movedSinceTaken.clear()
  liveRefreshUnsaid = false
  if (scope !== seenScope) {
    seenScope = scope
    return
  }
  const lines = [
    ...left.map(([, title]) => `“${title}” no longer waits for you.`),
    ...arrived.map(([, title]) => `A question waits for you in “${title}”.`),
  ]
  if (!lines.length) return
  unspoken.push(...lines)
  // A polite region whose new text equals its old text is not read again, so each message first empties it.
  waitingAnnouncement.value = ''
  clearTimeout(announceTimer)
  announceTimer = setTimeout(() => {
    waitingAnnouncement.value = unspoken.join(' ')
    unspoken = []
  }, ANNOUNCE_REWRITE_MS)
}

// A turn or background work starting or ending anywhere moves its row between Running and the rest. No event's payload
// is trusted, since two threads can publish theirs out of order: every section is read again, once for a burst.
const LIVE_REFRESH_MS = 300
let liveRefresh: ReturnType<typeof setTimeout> | undefined
let liveRefreshOwed = false
function scheduleLiveRefresh() {
  clearTimeout(liveRefresh)
  liveRefresh = setTimeout(() => void refreshLive(), LIVE_REFRESH_MS)
}

async function refreshLive() {
  liveRefresh = undefined
  // A read re-renders the rows, which would drop a rename's draft (and its blur would save it half typed) or the tag
  // editor's focus: it waits for the edit to end.
  if (renamingId.value != null || taggingId.value != null) {
    liveRefreshOwed = true
    return
  }
  liveRefreshOwed = false
  liveRefreshUnsaid = true
  await settle([load({ silent: true }), loadPinned(), loadRunning(), loadGroups({ silent: true })])
  // A selected row that moved to Running is out of sight, so Delete must not take it.
  const shown = new Set(conversations.value.map(c => c.id))
  if ([...selectedIds.value].some(id => !shown.has(id))) {
    selectedIds.value = new Set([...selectedIds.value].filter(id => shown.has(id)))
  }
}

watch([renamingId, taggingId], ([renaming, tagging]) => {
  if (renaming == null && tagging == null && liveRefreshOwed) scheduleLiveRefresh()
})

const { onEvent, onOpen } = useEventBus()
onEvent('conversation.busy', scheduleLiveRefresh)
onEvent('conversation.background_work', scheduleLiveRefresh)
// A question asked or closed anywhere adds or takes away its conversation's mark. Each registry changes its map before
// it publishes, so the read already counts the change.
for (const type of ['codingrun.jclawedit', 'codingrun.jclawedit.closed', 'mcp.elicitation', 'mcp.elicitation.closed']) {
  onEvent(type, scheduleLiveRefresh)
}
// The bus replays nothing, so a turn that started or ended while it was down is read here.
onOpen(scheduleLiveRefresh)
onUnmounted(() => {
  clearTimeout(liveRefresh)
  clearTimeout(announceTimer)
})

// Rows keyed by conversation, so a refresh that moves rows leaves the keyboard on the same conversation.
const conversationRowId = (c: Conversation) => String(c.id)

// Running and Pinned are v-if'd on their rows, so a refresh that empties one while focus is inside unmounts the focused
// element and drops focus to the body: the next table takes it. Read before the render, which removes what held focus.
type FocusableTable = { focus: () => void }
const runningSection = ref<HTMLElement | null>(null)
const pinnedSection = ref<HTMLElement | null>(null)
const pinnedTable = ref<FocusableTable | null>(null)
const listTable = ref<FocusableTable | null>(null)
function handFocusOnWhenEmptied(count: () => number, section: Ref<HTMLElement | null>, next: () => FocusableTable | null) {
  watch(count, (rows) => {
    if (rows > 0 || !section.value?.contains(document.activeElement)) return
    void nextTick(() => {
      if (document.activeElement !== document.body && document.activeElement !== null) return
      next()?.focus()
    })
  }, { flush: 'pre' })
}
handFocusOnWhenEmptied(() => runningConversations.value.length, runningSection, () => pinnedTable.value ?? listTable.value)
handFocusOnWhenEmptied(() => pinnedConversations.value.length, pinnedSection, () => listTable.value)

watch(view, () => {
  page.value = 1
  selectedIds.value = new Set()
  taggingId.value = null
  deleteAllError.value = null
  void reload({ newScope: true })
})

await reload()

function onFiltersChanged(filters: Filter[]) {
  activeFilters.value = filters
  page.value = 1
  selectedIds.value = new Set()
  void reload({ newScope: true })
}

// A header click emits the new sort state; refetch from page 1 with the
// server-side sort applied (dropping any carried-over selection).
function onSortChange(s: SortingState) {
  sortState.value = s
  page.value = 1
  selectedIds.value = new Set()
  void reload({ newScope: true })
}

function exportAllConversations() {
  const csv = [
    ['ID', 'Name', 'Channel', 'Agent', 'Peer', 'Messages', 'Created', 'Updated'].join(','),
    ...[...groups.value.flatMap(g => g.conversations), ...runningConversations.value, ...pinnedConversations.value,
      ...conversations.value].map(c =>
      [c.id, `"${(c.preview || '').replaceAll('"', '""')}"`, c.channelType, c.agentName, c.peerId || '', c.messageCount, c.createdAt, c.updatedAt].join(','),
    ),
  ].join('\n')
  const blob = new Blob([csv], { type: 'text/csv' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = 'conversations.csv'
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}

// A page turn reads the paged list alone, which holds no waiting row that the Running or unlinked active read lacks: a
// question waits only on a running turn. Its read can overtake a live refresh's, which then says nothing, so a comparison
// still owed once it lands goes to one more live refresh, which reads every section.
async function goto(p: number) {
  if (p < 1 || p > totalPages.value || p === page.value) return
  page.value = p
  selectedIds.value = new Set()
  if (await load() && comparisonOwed()) scheduleLiveRefresh()
}

const selectedConvo = ref<Conversation | null>(null)
const messages = ref<Message[]>([])

const selectedIds = ref<Set<number>>(new Set())
const deletingBulk = ref(false)

const allSelected = computed(() => {
  if (!conversations.value.length) return false
  return conversations.value.every(c => selectedIds.value.has(c.id))
})

const someSelected = computed(() => selectedIds.value.size > 0 && !allSelected.value)

function toggleSelection(id: number) {
  const next = new Set(selectedIds.value)
  if (next.has(id)) next.delete(id)
  else next.add(id)
  selectedIds.value = next
}

function toggleSelectAll() {
  if (allSelected.value) {
    selectedIds.value = new Set()
  }
  else {
    selectedIds.value = new Set(conversations.value.map(c => c.id))
  }
}

async function deleteSelected() {
  if (!selectedIds.value.size) return
  const count = selectedIds.value.size
  const ok = await confirm({
    title: 'Delete conversations',
    message: `Delete ${count} conversation${count === 1 ? '' : 's'}? This cannot be undone.`,
    confirmText: 'Delete',
    variant: 'danger',
  })
  if (!ok) return
  deletingBulk.value = true
  const res = await mutate('/api/conversations', {
    method: 'DELETE',
    body: { ids: Array.from(selectedIds.value) },
  })
  if (res !== null) {
    selectedIds.value = new Set()
    await load()
  }
  deletingBulk.value = false
}

const filterBar = ref<{ addFilter: (key: string, value: string) => void, focusQuery: () => void } | null>(null)
const { searchNote, searchDescribedBy, deleteAllWait, focusSearch, afterFailedDelete } = useSearchIndexNote(filterBar)

const deletingAll = ref(false)
const { saveError: deleteAllError, attempt } = useSaveAttempt()
const afterFailedDeleteAll = afterFailedDelete(deleteAllError, reload)
// The groups view has no "Delete all matching" to hold.
const deleteAllHeldBy = computed(() =>
  view.value === 'list' && getFilterValue('q') && total.value > 0 ? deleteAllWait.value : undefined)

interface DeleteFilterPayload {
  channel?: string
  agentId?: number
  name?: string
  peer?: string
  starred?: boolean
  side?: boolean
  tag?: string[]
  q?: string
}

/**
 * Build the filter object the server understands. Mirrors the param-set logic
 * in {@link load} but emits a JSON object suitable for the
 * {@code DELETE /api/conversations} body. Returns the resolved agentId
 * (number or undefined) so the description can echo a human-readable name
 * separately.
 */
function activeFilterPayload(): DeleteFilterPayload {
  const out: DeleteFilterPayload = {}
  const name = getFilterValue('name')
  const channel = getFilterValue('channel')
  const peer = getFilterValue('peer')
  // q narrows the count the confirm dialog quotes, so it has to narrow the
  // delete as well — omitting it would destroy every row the other filters
  // match instead of the keyword-matched subset the operator was shown.
  const q = getFilterValue('q')
  if (q) out.q = q
  if (name) out.name = name
  if (channel) out.channel = channel
  if (peer) out.peer = peer
  const starred = getFilterFlag('starred')
  if (starred !== undefined) out.starred = starred
  const side = getFilterFlag('side')
  if (side !== undefined) out.side = side
  const tags = filteredTags()
  if (tags.length) out.tag = tags
  if (filterAgentId.value != null) out.agentId = filterAgentId.value
  return out
}

/** Human-readable echo of the active filters for the confirm message. */
function activeFilterDescription(): string {
  const parts: string[] = []
  for (const f of activeFilters.value) {
    if (f.value) parts.push(`${f.key}:${f.value}`)
  }
  return parts.join(' ')
}

async function deleteAll() {
  if (deletingAll.value || total.value <= 0) return
  const filterDesc = activeFilterDescription()
  const scope = filterDesc ? ` matching ${filterDesc}` : ''
  const ok = await confirm({
    title: 'Delete all conversations',
    message: `Delete all ${total.value} conversation${total.value === 1 ? '' : 's'}${scope}? This cannot be undone.`,
    confirmText: `Delete ${total.value}`,
    variant: 'danger',
    requireText: 'delete',
  })
  if (!ok) return
  deletingAll.value = true
  const deleted = await attempt(() => $fetch('/api/conversations', {
    method: 'DELETE',
    body: { filter: activeFilterPayload() },
  }))
  if (deleted) {
    selectedIds.value = new Set()
    page.value = 1
    await load()
  }
  else {
    await afterFailedDeleteAll()
  }
  deletingAll.value = false
}

/**
 * Star, pin and rename all move a row between the pinned section, the current
 * page and the filtered-out set, so each one refetches every section rather than
 * patching the row in place.
 */
async function toggleStar(convo: Conversation) {
  actionNotice.value = null
  const res = await mutate(`/api/conversations/${convo.id}/star`, { method: convo.starred ? 'DELETE' : 'PUT' })
  if (res === null) {
    actionNotice.value = 'Could not update the star on that conversation.'
    return
  }
  await reload({ moved: convo.id })
}

const { mutate: mutatePin, errorDetails: pinError } = useApiMutation()
async function togglePin(convo: Conversation) {
  actionNotice.value = null
  const res = await mutatePin(`/api/conversations/${convo.id}/pin`, { method: convo.pinned ? 'DELETE' : 'PUT' })
  if (res === null) {
    // The pin PUT 409s at the cap; the server's message names the limit.
    actionNotice.value = pinError.value?.message ?? 'Could not update the pin on that conversation.'
    return
  }
  selectedIds.value = new Set()
  await reload({ moved: convo.id })
}

function startRename(convo: Conversation) {
  actionNotice.value = null
  renamingId.value = convo.id
}

function cancelRename() {
  renamingId.value = null
}

/**
 * Commit an inline rename. Called from both Enter and blur, and blur fires
 * again as the input unmounts — the renamingId guard is what keeps that from
 * sending the PUT twice.
 */
async function commitRename(convo: Conversation, value: string) {
  if (renamingId.value !== convo.id) return
  renamingId.value = null
  const name = value.trim()
  if (!name || name === (convo.preview ?? '')) return
  const res = await mutate(`/api/conversations/${convo.id}/name`, { method: 'PUT', body: { name } })
  if (res === null) {
    actionNotice.value = 'Could not rename that conversation.'
    return
  }
  await reload({ moved: convo.id })
}

/**
 * Renaming swaps the whole Name cell for this input. The draft is never bound back into a ref: reading it off the event
 * at commit time keeps the cell from re-rendering on every keystroke, which would drop the caret.
 */
function renameInput(convo: Conversation, v: string | null) {
  return h('input', {
    'type': 'text',
    'value': v ?? '',
    'maxlength': 100,
    'aria-label': 'Conversation name',
    'data-testid': 'rename-input',
    'class': 'w-full max-w-56 bg-surface-elevated border border-ring px-1.5 py-0.5 text-sm text-fg-strong focus:outline-hidden',
    'onVnodeMounted': ({ el }) => {
      const input = el as HTMLInputElement
      input.focus()
      input.select()
    },
    'onClick': (e: Event) => e.stopPropagation(),
    'onKeydown': (e: KeyboardEvent) => {
      if (e.key === 'Enter') {
        e.preventDefault()
        commitRename(convo, (e.target as HTMLInputElement).value)
      }
      else if (e.key === 'Escape') {
        e.preventDefault()
        cancelRename()
      }
    },
    'onBlur': (e: FocusEvent) => commitRename(convo, (e.target as HTMLInputElement).value),
  })
}

/** Waiting leads: the one badge that asks the operator for something. */
function rowBadges(convo: Conversation) {
  return [
    ...(isWaiting(convo) ? [h(ConversationWaitingBadge, { count: convo.questionsWaiting ?? 0, until: convo.waitingUntil })] : []),
    ...(convo.running ? [h(ConversationRunningBadge, { since: convo.runningSince })] : []),
    ...(convo.backgroundGoing ? [h(ConversationBackgroundBadge, { count: convo.backgroundGoing })] : []),
  ]
}

function toggleTagging(convo: Conversation) {
  actionNotice.value = null
  taggingId.value = taggingId.value === convo.id ? null : convo.id
}

/**
 * Patched in place so the open editor keeps its focus. A row that no longer carries every tag the list is filtered by
 * has left the set the count describes, so then every section refetches.
 */
function onTagsSaved(id: number, tags: string[]) {
  const patch = (rows: Conversation[]) => rows.map(c => (c.id === id ? { ...c, tags } : c))
  conversations.value = patch(conversations.value)
  pinnedConversations.value = patch(pinnedConversations.value)
  groups.value = groups.value.map(g => ({ ...g, conversations: patch(g.conversations) }))
  void loadTagsInUse()
  if (!filteredTags().every(t => tags.includes(t))) {
    taggingId.value = null
    void reload({ moved: id })
  }
}

// The bar suggests these once `tag:` is typed, most used first as the server orders them.
const tagsInUse = ref<ConversationTagCount[]>([])
const filterSuggestions = computed<Record<string, ValueSuggestion[]>>(() => ({
  tag: tagsInUse.value.map(t => ({ value: t.tag, count: t.count })),
}))

async function loadTagsInUse() {
  try {
    tagsInUse.value = (await $fetch<ConversationTagCount[]>('/api/conversations/tags')) ?? []
  }
  catch {
    // Suggestions only save typing: a tag filter still works typed in full.
    tagsInUse.value = []
  }
}
onMounted(() => {
  void loadTagsInUse()
})

const peekOpen = ref(false)

async function selectConversation(convo: Conversation) {
  selectedConvo.value = convo
  peekOpen.value = true
  messages.value = await fetchConversationMessages(convo.id) ?? []
}

function closePeek() {
  peekOpen.value = false
  // Keep selectedConvo so re-opening preserves last selection
}

// ── DataTable column definitions ────────────────────────────────────────────
const columns: DataTableColumn<Conversation>[] = [
  {
    id: 'select',
    header: () => h('input', {
      'type': 'checkbox',
      'checked': allSelected.value,
      'indeterminate': someSelected.value,
      'disabled': !conversations.value.length,
      'class': 'accent-red-500 align-middle',
      'name': 'select-all-conversations',
      'aria-label': 'Select all conversations on this page',
      'title': 'Select all on this page',
      'onChange': () => toggleSelectAll(),
    }),
    cell: ({ row }) => h('input', {
      'type': 'checkbox',
      'checked': selectedIds.value.has(row.original.id),
      'class': 'accent-red-500 align-middle',
      'name': 'select-conversation',
      'aria-label': 'Select this conversation',
      'onClick': (e: Event) => e.stopPropagation(),
      'onChange': () => toggleSelection(row.original.id),
    }),
    enableSorting: false,
    size: 40,
  },
  {
    accessorKey: 'preview',
    header: 'Name',
    cell: ({ row, getValue }) => {
      const v = getValue() as string | null
      const convo = row.original
      if (renamingId.value === convo.id) return renameInput(convo, v)
      const starred = convo.starred === true
      // JCLAW-267: session-mode subagent conversations carry a
      // parentConversationId — render an inline "subagent" pill alongside
      // the preview so operators can distinguish delegated runs from
      // user-initiated chats at a glance. Top-level rows have no badge.
      const parentId = convo.parentConversationId
      const children = [
        h('button', {
          'type': 'button',
          'class': starred
            ? 'shrink-0 text-amber-700 dark:text-amber-500 hover:text-amber-800 dark:hover:text-amber-400 transition-colors'
            : 'shrink-0 text-fg-muted hover:text-amber-700 dark:hover:text-amber-500 transition-colors',
          'title': starred ? 'Unstar' : 'Star',
          'aria-label': starred ? 'Unstar this conversation' : 'Star this conversation',
          'aria-pressed': starred,
          'data-testid': 'star-toggle',
          'onClick': (e: Event) => {
            e.stopPropagation()
            toggleStar(convo)
          },
        }, [h(starred ? StarSolidIcon : StarOutlineIcon, { class: 'w-4 h-4' })]),
        v
          ? h('span', { 'class': 'text-fg-primary truncate min-w-24 max-w-56 block', 'title': v, 'data-testid': 'conversation-title' }, v)
          : h('span', { class: 'text-fg-muted' }, '—'),
      ]
      // D23: a side conversation names the one it started from, which it outlives. Only the title truncates, so
      // "(deleted)" shows at every width.
      if (convo.sideOf) {
        const named = `Side of “${convo.sideOf.title}”`
        children.push(h('span', { 'class': 'flex min-w-0 max-w-56 gap-1 text-xs text-fg-muted', 'data-testid': 'side-of' }, [
          h('span', { class: 'truncate', title: named }, named),
          ...(convo.sideOf.deleted ? [h('span', { class: 'shrink-0' }, ' (deleted)')] : []),
        ]))
      }
      if (parentId != null) {
        children.push(
          h('span', {
            class: 'inline-flex items-center px-1.5 py-0.5 text-xs font-mono uppercase tracking-wide rounded bg-blue-100 dark:bg-blue-900/40 text-blue-700 dark:text-blue-300',
            title: `Subagent run spawned from conversation #${parentId}`,
          }, 'subagent'),
        )
      }
      const badges = rowBadges(convo)
      // As in the Agent cell, grid-cols-1 lets the title shrink below its max-w-56: at 1280, with a select column and a
      // WhatsApp row's channel and peer, the other columns leave it about 210 px, and a side conversation's line shares it.
      // Only the title line: a badge cannot shrink, so the badges must still set the column's minimum or they spill
      // over the Channel text. min-w-30 holds the star and the title's 6rem floor, so a narrow table scrolls instead of
      // squeezing the title to nothing at 640 and 320.
      const name = h('span', { class: 'grid min-w-30 grid-cols-1' }, [
        h('span', { class: 'inline-flex min-w-0 max-w-full items-center gap-1.5' }, children),
      ])
      // The badges wrap under the name rather than widen the column: the table sizes columns to their content, and a
      // row with both badges pushed Actions past the edge of a 1400 px window.
      const nameLine = badges.length
        ? h('span', { class: 'inline-flex max-w-full flex-wrap items-center gap-x-1.5 gap-y-1' },
            [name, h('span', { class: 'inline-flex flex-wrap items-center gap-1.5' }, badges)])
        : name
      const editing = taggingId.value === convo.id
      if (!convo.tags?.length && !editing) return nameLine
      return h('div', { class: 'flex flex-col gap-1' }, [nameLine, h(ConversationTags, {
        'conversationId': convo.id,
        'tags': convo.tags ?? [],
        editing,
        'autofocus': true,
        'filterable': true,
        'onUpdate:tags': (tags: string[]) => onTagsSaved(convo.id, tags),
        'onDone': () => { taggingId.value = null },
        'onFilter': (tag: string) => filterBar.value?.addFilter('tag', tag),
      })])
    },
  },
  {
    accessorKey: 'channelType',
    header: 'Channel',
    cell: ({ getValue }) => h('span', { class: 'font-mono text-xs bg-muted px-1.5 py-0.5 text-fg-primary' }, getValue() as string),
  },
  {
    accessorKey: 'agentName',
    header: 'Agent',
    // grid-cols-1 is minmax(0, 1fr): the name sets no minimum width, so the table cuts it short before Actions leaves
    // the window. No fixed cap fits every channel: a WhatsApp row's channel and peer leave it about 60 px at 1280.
    cell: ({ getValue }) => {
      const name = getValue() as string
      return h('span', { class: 'grid grid-cols-1' }, [
        h('span', { 'class': 'text-fg-primary truncate', 'title': name, 'data-testid': 'agent-name' }, name),
      ])
    },
  },
  {
    accessorKey: 'peerId',
    header: 'Peer',
    cell: ({ getValue }) => h('span', { class: 'text-fg-muted font-mono text-xs' }, (getValue() as string) || '—'),
  },
  {
    accessorKey: 'messageCount',
    header: 'Messages',
    cell: ({ getValue }) => h('span', { class: 'text-fg-muted' }, String(getValue())),
  },
  {
    accessorKey: 'updatedAt',
    header: 'Last Activity',
    cell: ({ getValue }) => h('span', { class: 'text-fg-muted text-xs' }, new Date(getValue() as string).toLocaleString()),
  },
  {
    id: 'actions',
    // Right-aligned to sit over the justify-end buttons below, as on the Subagents and Tasks lists.
    header: () => h('div', { class: 'w-full text-right' }, 'Actions'),
    enableSorting: false,
    size: 172,
    cell: ({ row }) => h('div', { class: 'flex items-center justify-end gap-0.5' }, [
      h('button', {
        'type': 'button',
        'class': taggingId.value === row.original.id
          ? 'p-1 text-fg-strong transition-colors'
          : 'p-1 text-fg-muted hover:text-fg-strong transition-colors',
        'title': 'Edit tags',
        'aria-label': 'Edit this conversation\'s tags',
        'aria-pressed': taggingId.value === row.original.id,
        'data-testid': 'tags-button',
        'onClick': (e: Event) => {
          e.stopPropagation()
          toggleTagging(row.original)
        },
      }, [h(TagIcon, { class: 'w-4 h-4' })]),
      h('button', {
        'type': 'button',
        'class': 'p-1 text-fg-muted hover:text-fg-strong transition-colors',
        'title': 'Rename',
        'aria-label': 'Rename this conversation',
        'data-testid': 'rename-button',
        'onClick': (e: Event) => {
          e.stopPropagation()
          startRename(row.original)
        },
      }, [h(PencilSquareIcon, { class: 'w-4 h-4' })]),
      h('button', {
        'type': 'button',
        'class': row.original.pinned
          ? 'p-1 text-emerald-600 dark:text-emerald-400 transition-colors'
          : 'p-1 text-fg-muted hover:text-fg-strong transition-colors',
        'title': row.original.pinned ? 'Unpin' : 'Pin to top',
        'aria-label': row.original.pinned ? 'Unpin this conversation' : 'Pin this conversation',
        'aria-pressed': row.original.pinned === true,
        'data-testid': 'pin-toggle',
        'onClick': (e: Event) => {
          e.stopPropagation()
          togglePin(row.original)
        },
      }, [
        h('svg', {
          class: 'w-4 h-4',
          fill: row.original.pinned ? 'currentColor' : 'none',
          stroke: 'currentColor',
          viewBox: '0 0 24 24',
        }, [
          // Hand-rolled pushpin: Heroicons v2 ships no pin glyph, and MapPin
          // reads as a location marker rather than "keep this at the top".
          h('path', {
            'stroke-linecap': 'round',
            'stroke-linejoin': 'round',
            'stroke-width': '1.5',
            'd': 'M9 3h6v6l3 3v2h-5v5l-1 3-1-3v-5H6v-2l3-3V3Z',
          }),
        ]),
      ]),
      h('button', {
        type: 'button',
        class: 'p-1 text-fg-muted hover:text-fg-strong transition-colors',
        title: 'View details',
        onClick: (e: Event) => {
          e.stopPropagation()
          navigateTo(`/conversations/${row.original.id}`)
        },
      }, [
        h('svg', {
          class: 'w-4 h-4', fill: 'none', stroke: 'currentColor', viewBox: '0 0 24 24',
        }, [
          // Heroicons v2 "eye" outline — outer almond + inner pupil. Two
          // paths because the row-click default (open in /chat) covers the
          // chat affordance, so this slot is repurposed for "view this
          // conversation's detail page" — the read-only deep view that
          // doesn't load the agent runner.
          h('path', {
            'stroke-linecap': 'round',
            'stroke-linejoin': 'round',
            'stroke-width': '1.5',
            'd': 'M2.036 12.322a1.012 1.012 0 010-.639C3.423 7.51 7.36 4.5 12 4.5c4.638 0 8.573 3.007 9.963 7.178.07.207.07.431 0 .639C20.577 16.49 16.64 19.5 12 19.5c-4.638 0-8.573-3.007-9.963-7.178z',
          }),
          h('path', {
            'stroke-linecap': 'round',
            'stroke-linejoin': 'round',
            'stroke-width': '1.5',
            'd': 'M15 12a3 3 0 11-6 0 3 3 0 016 0z',
          }),
        ]),
      ]),
      h('button', {
        type: 'button',
        class: 'p-1 text-fg-muted hover:text-fg-strong transition-colors',
        title: 'Quick preview',
        onClick: (e: Event) => {
          e.stopPropagation()
          selectConversation(row.original)
        },
      }, [
        h('svg', {
          class: 'w-4 h-4', fill: 'none', stroke: 'currentColor', viewBox: '0 0 24 24',
        }, [
          h('path', {
            'stroke-linecap': 'round',
            'stroke-linejoin': 'round',
            'stroke-width': '1.5',
            'd': 'M4 4h16v16H4z M14 4v16',
          }),
        ]),
      ]),
    ]),
  },
]

// The pinned and running sections are tables of their own, so they drop the
// select column: bulk delete operates on the paginated list, and "Delete all
// matching" skips pinned and running rows server-side. Unpinning a
// conversation, or its turn ending, returns it to the selectable list.
const pinnedColumns = columns.filter(c => c.id !== 'select')
</script>

<template>
  <div>
    <div class="flex max-sm:flex-wrap items-center justify-between gap-y-2 mb-6">
      <div class="flex items-center gap-3">
        <h1 class="text-lg font-semibold text-fg-strong">
          Conversations
        </h1>
        <div
          v-if="!hasNoData"
          class="inline-flex border border-input divide-x divide-input"
          role="tablist"
          aria-label="Conversation view"
        >
          <button
            v-for="opt in VIEWS"
            :key="opt.id"
            type="button"
            role="tab"
            :aria-selected="view === opt.id"
            :title="`${opt.label} view`"
            :aria-label="`${opt.label} view`"
            class="p-2 inline-flex items-center transition-colors"
            :class="view === opt.id ? 'bg-muted text-fg-strong' : 'text-fg-muted hover:text-fg-strong'"
            @click="view = opt.id"
          >
            <component
              :is="opt.icon"
              class="w-4 h-4"
              aria-hidden="true"
            />
          </button>
        </div>
      </div>
      <div
        v-if="!hasNoData"
        class="flex items-center gap-2"
      >
        <button
          :disabled="!selectedIds.size || deletingBulk"
          class="px-3 py-1.5 bg-red-700 text-white text-xs font-medium hover:bg-red-600 disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
          @click="deleteSelected"
        >
          {{ deletingBulk ? 'Deleting...' : `Delete${selectedIds.size ? ' ' + selectedIds.size : ''}` }}
        </button>
        <!--
          "Delete all" is a separate destructive surface from "Delete N"
          (selection-driven). It only appears when the matching count is
          greater than zero — there is nothing to delete in an empty list,
          and showing a disabled button there would be visual noise. When
          a filter is active, the button wipes only the matching subset;
          the confirm dialog echoes the filter so the user knows the scope
          before typing 'delete' to commit.
        -->
        <!-- The groups view leaves it out: its count is the Not linked rows, and a delete beside the groups would read
             as deleting them too. -->
        <button
          v-if="total > 0 && view === 'list'"
          :disabled="deletingAll || !!deleteAllHeldBy"
          :title="deleteAllHeldBy"
          class="px-3 py-1.5 border border-red-700 text-red-700 dark:text-red-400 text-xs font-medium hover:bg-red-700 hover:text-white disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
          @click="deleteAll"
        >
          {{ deletingAll ? 'Deleting...' : `Delete all${activeFilters.length ? ' matching' : ''}` }}
        </button>
      </div>
    </div>

    <!-- Outside every v-if, so the region is in the page before its first message. A status region, not <output>, which is form-associated (as NotificationBar.vue's toasts). -->
    <p
      class="sr-only"
      role="status"
      data-testid="waiting-status"
    >
      {{ waitingAnnouncement }}
    </p>

    <!-- Empty-state landing: zero conversations AND no active filters.
         Hides the filter / table / pagination chrome to give a focused
         first-run nudge toward starting a chat. The "no rows after a
         filter" case continues to use the table's built-in empty message
         (kept on the DataTable below) so the user can still see and edit
         the filter that produced no results. -->
    <section
      v-if="hasNoData"
      class="rounded-lg border border-dashed border-zinc-300 bg-zinc-50 px-6 py-12 text-center dark:border-zinc-700 dark:bg-zinc-900/30"
    >
      <ChatBubbleLeftRightIcon class="mx-auto h-10 w-10 text-zinc-400" />
      <h2 class="mt-3 text-sm font-medium text-zinc-700 dark:text-zinc-300">
        No conversations yet
      </h2>
      <p class="mt-1 text-sm text-zinc-500 dark:text-zinc-400">
        <!-- Link text sits flush against the opening/closing tags (no
             newline between `>` and "new chat" or between "new chat" and
             `</NuxtLink>`) so Vue's "condense" whitespace mode doesn't
             leak a trailing space into the rendered <a>, which would
             otherwise show as a visible gap before the comma. -->
        Start a <NuxtLink
          to="/chat"
          class="font-medium text-emerald-700 underline underline-offset-2 hover:decoration-2 dark:text-emerald-400"
        >new chat</NuxtLink>,
        send a message to one of your bound Telegram bots, or hook up another channel —
        every back-and-forth shows up here.
      </p>
    </section>

    <template v-else>
      <!-- Filter bar -->
      <div class="mb-3">
        <FilterBar
          ref="filterBar"
          storage-key="conversations"
          placeholder="Filter... (e.g., q:morning agent:main tag:launch)"
          :filter-keys="['q', 'name', 'channel', 'agent', 'peer', 'tag', 'starred', 'side']"
          :repeatable-keys="['tag']"
          :value-suggestions="filterSuggestions"
          :described-by="searchDescribedBy"
          @update:filters="onFiltersChanged"
          @export="exportAllConversations"
        />
        <SearchIndexNote
          ref="searchNote"
          class="mt-2"
          :scopes="['CONVERSATION_MESSAGE']"
          :query="getFilterValue('q')"
          :loading="loading || groupsLoading"
          :failed="!!(listError || groupsError)"
          :delete-all-held="!!deleteAllHeldBy"
          @ended="reload()"
        />
      </div>

      <ApiErrorAlert
        :error="listError"
        headline="Could not load conversations"
        :retry="reload"
        :retrying="loading"
        class="mb-3"
        @recovered="focusSearch"
      />
      <ApiErrorAlert
        :error="deleteAllError"
        class="mb-3"
      />

      <!-- Row-action failures (most often the pin cap's 409) surface here
           rather than as a console-only error the operator never sees. -->
      <div
        v-if="actionNotice"
        class="mb-3 flex items-center justify-between gap-3 border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-300"
        role="status"
      >
        <span>{{ actionNotice }}</span>
        <button
          type="button"
          class="text-amber-800 hover:text-amber-950 dark:text-amber-300/70 dark:hover:text-amber-300"
          aria-label="Dismiss notice"
          @click="actionNotice = null"
        >
          ×
        </button>
      </div>

      <!-- Running section, as the Pinned one below: its own request, outside the paginated set. -->
      <section
        v-if="runningConversations.length"
        ref="runningSection"
        class="mb-4 bg-surface-elevated border border-border"
      >
        <div class="flex items-center justify-between px-4 py-2 border-b border-border">
          <!-- The count sits inside the heading, so a screen reader's heading list says it without entering the table. -->
          <h2 class="inline-flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs font-medium uppercase tracking-wide text-fg-muted">
            <span class="inline-flex items-center gap-1.5">
              <span
                class="h-1.5 w-1.5 rounded-full bg-blue-500 motion-safe:animate-pulse"
                aria-hidden="true"
              />
              Running
            </span>
            <!-- The "·" wraps with the count, so a narrow heading never ends a line on it. -->
            <span
              v-if="runningWaiting"
              class="inline-flex items-center gap-1.5"
            >
              <span class="sr-only">, </span>
              <span aria-hidden="true">·</span>
              <span
                class="text-amber-800 dark:text-amber-300"
                data-testid="running-waiting"
              >{{ runningWaiting }} waiting for you</span>
            </span>
          </h2>
          <span
            class="text-xs text-fg-muted"
            data-testid="running-count"
          >{{ runningConversations.length }}</span>
        </div>
        <DataTable
          data-testid="running-conversations"
          :columns="pinnedColumns"
          :data="runningConversations"
          :get-row-id="conversationRowId"
          @row-click="(c: Conversation) => navigateTo(`/chat?conversation=${c.id}`)"
        />
      </section>

      <!-- Pinned section. Its own table rather than a leading group inside the
           main one: the rows come from a separate request, so they're outside
           the paginated set and must not affect its "Showing X-Y of N". -->
      <section
        v-if="pinnedConversations.length"
        ref="pinnedSection"
        class="mb-4 bg-surface-elevated border border-border"
      >
        <div class="flex items-center justify-between px-4 py-2 border-b border-border">
          <h2 class="text-xs font-medium uppercase tracking-wide text-fg-muted">
            Pinned
          </h2>
          <span class="text-xs text-fg-muted">{{ pinnedConversations.length }} of {{ MAX_PINNED }}</span>
        </div>
        <DataTable
          ref="pinnedTable"
          data-testid="pinned-conversations"
          :columns="pinnedColumns"
          :data="pinnedConversations"
          :get-row-id="conversationRowId"
          @row-click="(c: Conversation) => navigateTo(`/chat?conversation=${c.id}`)"
        />
      </section>

      <template v-if="view === 'groups'">
        <ApiErrorAlert
          :error="groupsError"
          headline="Could not load the linked groups"
          :retry="loadGroups"
          :retrying="groupsLoading"
          class="mb-3"
          @recovered="focusSearch"
        />
        <section
          v-for="group in groups"
          :key="groupKey(group)"
          class="mb-4 bg-surface-elevated border border-border"
          data-testid="conversation-group"
        >
          <h2 class="border-b border-border">
            <button
              type="button"
              class="flex w-full items-center justify-between gap-3 px-4 py-2 text-left"
              :aria-expanded="!collapsedGroups.has(groupKey(group))"
              @click="toggleGroup(group)"
            >
              <span class="flex min-w-0 items-center gap-2">
                <ChevronRightIcon
                  class="w-3.5 h-3.5 shrink-0 text-fg-muted transition-transform"
                  :class="collapsedGroups.has(groupKey(group)) ? '' : 'rotate-90'"
                  aria-hidden="true"
                />
                <!-- A collapsed group draws no rows, so its heading is what says a member waits. The count wraps under the
                     label where both do not fit, so the label keeps its width. -->
                <span class="flex min-w-0 flex-wrap items-center gap-x-1.5 gap-y-0.5">
                  <span
                    class="max-w-full truncate text-sm font-medium text-fg-strong"
                    data-testid="group-label"
                  >{{ group.label || 'Untitled' }}</span>
                  <span
                    v-if="groupWaiting(group)"
                    class="inline-flex shrink-0 items-center gap-1.5 text-xs font-medium"
                  >
                    <span class="sr-only">, </span>
                    <span
                      class="text-fg-muted"
                      aria-hidden="true"
                    >·</span>
                    <span
                      class="text-amber-800 dark:text-amber-300"
                      data-testid="group-waiting"
                    >{{ groupWaiting(group) }} waiting for you</span>
                  </span>
                </span>
              </span>
              <span class="sr-only">, </span>
              <span
                class="shrink-0 text-xs text-fg-muted"
                data-testid="group-size"
              >{{ group.size }} conversations</span>
            </button>
          </h2>
          <DataTable
            v-if="!collapsedGroups.has(groupKey(group))"
            :columns="pinnedColumns"
            :data="group.conversations"
            :get-row-id="conversationRowId"
            @row-click="(c: Conversation) => navigateTo(`/chat?conversation=${c.id}`)"
          />
        </section>
        <p
          v-if="!groups.length && !groupsError"
          class="mb-4 text-sm text-fg-muted"
          data-testid="no-groups"
        >
          {{ activeFilters.length ? 'No linked conversations match these filters.' : 'No conversations are linked yet. Link them from a conversation\'s details page.' }}
        </p>
      </template>

      <!-- List view, or the groups view's Not linked rows -->
      <div class="bg-surface-elevated border border-border">
        <div
          v-if="view === 'groups' || pinnedConversations.length || runningConversations.length"
          class="px-4 py-2 border-b border-border"
        >
          <h2
            v-if="view === 'groups'"
            class="inline-flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs font-medium uppercase tracking-wide text-fg-muted"
          >
            Not linked
            <span
              v-if="unlinkedWaitingText"
              class="inline-flex items-center gap-1.5"
            >
              <span class="sr-only">, </span>
              <span aria-hidden="true">·</span>
              <span
                class="text-amber-800 dark:text-amber-300"
                data-testid="unlinked-waiting"
              >{{ unlinkedWaitingText }}</span>
            </span>
          </h2>
          <h2
            v-else
            class="text-xs font-medium uppercase tracking-wide text-fg-muted"
          >
            All conversations
          </h2>
        </div>
        <DataTable
          ref="listTable"
          data-testid="conversation-list"
          :columns="columns"
          :data="conversations"
          :get-row-id="conversationRowId"
          :loading="loading"
          manual-sorting
          empty-message="No matching conversations"
          @row-click="(c: Conversation) => navigateTo(`/chat?conversation=${c.id}`)"
          @sort-change="onSortChange"
        />
        <div
          v-if="total > 0"
          class="flex items-center justify-between px-4 py-2.5 border-t border-border text-xs text-fg-muted"
        >
          <span>Showing {{ rangeStart }}–{{ rangeEnd }} of {{ total }}</span>
          <div class="flex items-center gap-1">
            <button
              :disabled="page <= 1 || loading"
              class="px-2 py-1 border border-border rounded hover:text-fg-strong hover:border-ring disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
              @click="goto(page - 1)"
            >
              Prev
            </button>
            <span class="px-2">Page {{ page }} of {{ totalPages }}</span>
            <button
              :disabled="page >= totalPages || loading"
              class="px-2 py-1 border border-border rounded hover:text-fg-strong hover:border-ring disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
              @click="goto(page + 1)"
            >
              Next
            </button>
          </div>
        </div>
      </div>
    </template>

    <!-- PeekPanel for conversation detail -->
    <PeekPanel
      :open="peekOpen"
      :title="selectedConvo?.preview || 'Conversation'"
      :description="`${selectedConvo?.agentName || ''} · ${selectedConvo?.channelType || ''}`"
      @update:open="closePeek"
    >
      <template v-if="selectedConvo">
        <div class="flex flex-wrap gap-x-6 gap-y-1 text-xs text-fg-muted mb-4">
          <span>Channel: <strong class="text-fg-primary">{{ selectedConvo.channelType }}</strong></span>
          <span>Agent: <strong class="text-fg-primary">{{ selectedConvo.agentName }}</strong></span>
          <span>Peer: <strong class="text-fg-primary font-mono">{{ selectedConvo.peerId || '—' }}</strong></span>
          <span>Messages: <strong class="text-fg-primary">{{ selectedConvo.messageCount }}</strong></span>
        </div>
        <div class="space-y-3">
          <div
            v-for="msg in messages"
            :key="msg.id"
            :class="msg.role === 'user' ? 'ml-12' : msg.role === 'tool' ? 'ml-6' : ''"
          >
            <div class="flex items-center gap-2 mb-0.5">
              <span class="text-xs font-mono text-fg-muted">{{ msg.role }}</span>
              <span
                v-if="steeredOf(msg)"
                data-testid="message-steered"
                class="text-xs text-fg-muted"
              >{{ steeredOf(msg)!.label }}</span>
              <span
                v-if="includedOf(msg)"
                data-testid="message-included"
                class="text-xs text-fg-muted"
              >{{ includedLabel(includedOf(msg)!) }}</span>
              <span class="text-xs text-fg-muted">{{ new Date(msg.createdAt).toLocaleTimeString() }}</span>
            </div>
            <div
              data-testid="message-body-raw"
              class="bg-muted border border-border px-3 py-2 text-sm text-fg-primary whitespace-pre-wrap break-words"
            >
              {{ wordsOf(msg) || '(tool call)' }}
            </div>
          </div>
        </div>
      </template>
    </PeekPanel>
  </div>
</template>
