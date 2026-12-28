<script setup lang="ts">
/**
 * JCLAW-1247: an agent's workspace as an expandable tree with sizes and a total.
 *
 * A window onto the on-disk workspace, not a viewer: nothing here renders file content,
 * and the only change it makes is a delete. A sub-agent shows
 * its root agent's shared workspace, because that is the directory it writes into.
 */
import { ArchiveBoxArrowDownIcon, ArrowDownTrayIcon, CheckCircleIcon, ChevronRightIcon } from '@heroicons/vue/24/outline'
import { CheckIcon, DocumentIcon, DocumentTextIcon, FolderIcon, TrashIcon, XMarkIcon } from '@heroicons/vue/20/solid'
import type { ApiErrorDetails, WorkspaceEntry, WorkspaceListing, WorkspaceMatches } from '~/types/api'
import { formatSize } from '~/utils/format'
import { formatDateTime } from '~/utils/schedule'
import { workspaceEntryStyle } from '~/utils/workspace-files'

const props = defineProps<{ agentId: number | null }>()

// (1) Data layer: the root folder and every open folder under it, re-read whenever the agent
// changes. A folder's entries arrive when it is opened (JF-658): the whole tree of a large
// workspace was 30 MB and took seconds to walk. A folder whose `children` is null is not loaded.
// A folder's size and newest change, and the total, need a walk of the whole workspace, 2.5 s on
// 247k entries (2026-12-22), so the rows are read with `sizes=false` and counted apart.
// Shallow: the tree is replaced along the changed path on each load, never mutated.
const listing = shallowRef<WorkspaceListing | null>(null)
// So a rows read carries no agent's counts onto another agent's rows.
const listedFor = ref<number | null>(null)
const loading = ref(false)
const counting = ref(false)
const error = ref<ApiErrorDetails | null>(null)
const expandError = ref<ApiErrorDetails | null>(null)
const countError = ref<ApiErrorDetails | null>(null)
const latest = useLatestRequest()
// Apart from the rows' token, so a rows read the pointer or a tick starts never drops a count on its way.
const latestCount = useLatestRequest()
// Declared here because the immediate watcher below resets it on an agent switch.
const openDirs = ref<Record<string, boolean>>({})

function treeUrl(id: number) {
  return `/api/agents/${id}/workspace-tree`
}

// The open folders under `under` that show, each with every folder between them open too.
function openPaths(under = ''): string[] {
  const base = under ? `${under}/` : ''
  return Object.keys(openDirs.value).filter((path) => {
    if (!isOpen(path) || !path.startsWith(base)) return false
    for (let i = path.indexOf('/', base.length); i !== -1; i = path.indexOf('/', i + 1)) {
      if (!isOpen(path.slice(0, i))) return false
    }
    return true
  })
}

// An open folder the new listing left unloaded, because it was opened while the read was on its
// way, keeps the entries already shown until the next read brings them, and a folder the read did
// not count keeps its last count.
function carryOver(next: WorkspaceEntry[], prev: WorkspaceEntry[]): WorkspaceEntry[] {
  const before = new Map(prev.map(entry => [entry.path, entry]))
  return next.map((entry) => {
    const old = before.get(entry.path)
    if (entry.kind !== 'dir' || old?.kind !== 'dir') return entry
    const kept = { ...entry, size: entry.size ?? old.size, modified: entry.modified ?? old.modified }
    if (!old.children) return kept
    if (entry.children) return { ...kept, children: carryOver(entry.children, old.children) }
    return isOpen(entry.path) ? { ...kept, children: old.children } : kept
  })
}

// A count's folder sizes and times onto the rows on screen, which a later rows read may have
// replaced while the count walked: a folder the count did not see keeps what it had.
function withCounts(rows: WorkspaceEntry[], counted: WorkspaceEntry[]): WorkspaceEntry[] {
  const byPath = new Map(counted.map(entry => [entry.path, entry]))
  return rows.map((entry) => {
    const count = byPath.get(entry.path)
    if (entry.kind !== 'dir' || count?.kind !== 'dir') return entry
    const children = entry.children && count.children ? withCounts(entry.children, count.children) : entry.children
    return { ...entry, size: count.size, modified: count.modified, children }
  })
}

function graft(entries: WorkspaceEntry[], path: string, children: WorkspaceEntry[]): WorkspaceEntry[] {
  return entries.map((entry) => {
    if (entry.path === path) return { ...entry, children }
    if (entry.children && path.startsWith(`${entry.path}/`)) return { ...entry, children: graft(entry.children, path, children) }
    return entry
  })
}

// The rows, and the counts too unless `count` is false.
async function load(options?: { silent?: boolean, count?: boolean }) {
  const id = props.agentId
  const token = latest.begin()
  if (!id) {
    latestCount.begin()
    listing.value = null
    listedFor.value = null
    return
  }
  // A background poll must not flash the header status or blank a visible error mid-flight.
  const silent = options?.silent === true
  if (!silent) {
    loading.value = true
    error.value = null
  }
  const rows = $fetch<WorkspaceListing>(treeUrl(id), { query: { open: openPaths(), sizes: false } })
  if (options?.count !== false) void count(id, silent)
  try {
    const data = await rows
    if (!latest.isCurrent(token)) return
    // A poll already in flight when the pointer or focus arrived is dropped, as poll() skips one.
    if (silent && inList.value) return
    const prev = listedFor.value === id ? listing.value : null
    listing.value = prev ? { total: data.total ?? prev.total, entries: carryOver(data.entries, prev.entries) } : data
    listedFor.value = id
    error.value = null
    loadMissing()
  }
  catch (e) {
    if (!latest.isCurrent(token)) return
    // A failed background poll keeps the last good tree on screen; the next tick retries, and a
    // failure that persists still surfaces on the next agent switch or reload.
    if (silent && listing.value) return
    error.value = apiErrorDetails(e)
  }
  finally {
    if (latest.isCurrent(token)) loading.value = false
  }
}

// Folder sizes and times, and the total, refresh once a minute rather than every tick, as the
// Dashboard's workspace-size card does; a typed filter's search is such a walk too.
const COUNT_MS = 60_000
let countedAt = Number.NEGATIVE_INFINITY
let searchedAt = Number.NEGATIVE_INFINITY

function due(at: number) {
  return performance.now() - at >= COUNT_MS
}

async function count(id: number, silent: boolean) {
  const token = latestCount.begin()
  // From the start, so a count that keeps failing still walks the workspace once a minute at most.
  countedAt = performance.now()
  if (!silent) counting.value = true
  try {
    const data = await $fetch<WorkspaceListing>(treeUrl(id), { query: { open: openPaths() } })
    if (!latestCount.isCurrent(token)) return
    // A count can move rows under a sort by Size or Modified, so it waits as a rows poll does.
    if (silent && inList.value) return
    const prev = listedFor.value === id ? listing.value : null
    countError.value = null
    if (prev) {
      listing.value = { total: data.total, entries: withCounts(prev.entries, data.entries) }
      return
    }
    listing.value = data
    listedFor.value = id
    error.value = null
    loadMissing()
  }
  catch (e) {
    if (!latestCount.isCurrent(token) || silent) return
    countError.value = apiErrorDetails(e)
  }
  finally {
    if (latestCount.isCurrent(token)) counting.value = false
  }
}

const folderLoads = new Set<string>()

async function loadFolder(path: string) {
  const id = props.agentId
  if (!id || folderLoads.has(path)) return
  folderLoads.add(path)
  try {
    const data = await $fetch<WorkspaceListing>(treeUrl(id), { query: { path, open: openPaths(path) } })
    if (props.agentId !== id || !listing.value) return
    listing.value = { ...listing.value, entries: graft(listing.value.entries, path, data.entries) }
    expandError.value = null
  }
  catch (e) {
    if (props.agentId !== id) return
    openDirs.value[path] = false
    expandError.value = apiErrorDetails(e)
  }
  finally {
    folderLoads.delete(path)
  }
}

// Each folder that shows open with its entries not loaded: opened during a search, or while a
// read that did not ask for it was on its way.
function loadMissing() {
  const walk = (entries: WorkspaceEntry[]) => {
    for (const entry of entries) {
      if (entry.kind !== 'dir' || !isOpen(entry.path)) continue
      if (entry.children) walk(entry.children)
      else void loadFolder(entry.path)
    }
  }
  walk(listing.value?.entries ?? [])
}

// A search walks the whole workspace on the server, so it holds the matches apart from the tree.
const found = shallowRef<WorkspaceMatches | null>(null)
const foundFor = ref('')
const searchError = ref<ApiErrorDetails | null>(null)
const latestSearch = useLatestRequest()

async function search(q: string, options?: { silent?: boolean }) {
  const id = props.agentId
  const token = latestSearch.begin()
  if (!id) return
  searchedAt = performance.now()
  const silent = options?.silent === true
  try {
    const data = await $fetch<WorkspaceMatches>(treeUrl(id), { query: { q } })
    if (!latestSearch.isCurrent(token)) return
    if (silent && inList.value) return
    found.value = data
    foundFor.value = q
    searchError.value = null
  }
  catch (e) {
    if (!latestSearch.isCurrent(token)) return
    if (silent && foundFor.value === q) return
    found.value = null
    foundFor.value = q
    searchError.value = apiErrorDetails(e)
  }
}

async function refresh() {
  await Promise.all([load(), query.value ? search(query.value) : undefined])
}

watch(() => props.agentId, () => {
  openDirs.value = {}
  expandError.value = null
  countError.value = null
  void load()
}, { immediate: true })
defineExpose({ reload: refresh })

// Polled so a file a running agent writes appears without the operator clicking anything.
// A rows read lists only the folders on screen, so this cadence is affordable; counts wait for COUNT_MS.
const REFRESH_MS = 10_000
let timer: ReturnType<typeof setInterval> | null = null

// Skipped mid-delete: a listing read before the latest DELETE landed would put the entry back.
// Skipped while the pointer or keyboard focus is in the list, so a refresh under a sort by
// Modified or Size never moves a row, and its buttons, out from under a click.
function poll() {
  if (progress.value || inList.value) return
  if (query.value) {
    if (due(searchedAt)) void search(query.value, { silent: true })
    return
  }
  void load({ silent: true, count: due(countedAt) })
}

const pointerInList = ref(false)
const focusInList = ref(false)
const inList = computed(() => pointerInList.value || focusInList.value)

// Leaving the list catches up at once rather than waiting out the rest of the interval.
function onPointerLeave() {
  pointerInList.value = false
  if (!inList.value) poll()
}

// Only keyboard focus pauses: a click focuses its button too, and that focus outlives the pointer,
// so counting it would stop the refresh until the operator clicks somewhere else.
function onFocusIn(event: FocusEvent) {
  focusInList.value = (event.target as Element).matches(':focus-visible')
}

function onFocusOut(event: FocusEvent) {
  if ((event.currentTarget as Element).contains(event.relatedTarget as Node | null)) return
  focusInList.value = false
  if (!inList.value) poll()
}

function startPolling() {
  if (timer) return
  timer = setInterval(poll, REFRESH_MS)
}

function stopPolling() {
  if (!timer) return
  clearInterval(timer)
  timer = null
}

function onVisibility() {
  if (document.visibilityState !== 'visible') {
    stopPolling()
    return
  }
  // Catch up on what changed while the tab was away rather than waiting out a whole interval.
  poll()
  startPolling()
}

onMounted(() => {
  // The immediate watcher above already issued the first load.
  if (document.visibilityState === 'visible') startPolling()
  document.addEventListener('visibilitychange', onVisibility)
})

onBeforeUnmount(() => {
  stopPolling()
  document.removeEventListener('visibilitychange', onVisibility)
})

// (2) Tree rendering: the nested listing flattened to the rows currently expanded, or, while a
// filter is typed, the server's matches with the folders that lead to them.
interface Row { entry: WorkspaceEntry, depth: number }

const filter = ref('')
// The query trails the input by a beat, so a burst of keystrokes asks the server to walk the
// workspace once, not per key.
const query = ref('')
const FILTER_DEBOUNCE_MS = 300
let filterTimer: ReturnType<typeof setTimeout> | null = null
watch(filter, (value) => {
  if (filterTimer) clearTimeout(filterTimer)
  const next = value.trim().toLowerCase()
  if (!next) {
    query.value = ''
    return
  }
  filterTimer = setTimeout(() => {
    query.value = next
  }, FILTER_DEBOUNCE_MS)
})
onBeforeUnmount(() => {
  if (filterTimer) clearTimeout(filterTimer)
})
watch(() => props.agentId, () => {
  filter.value = ''
  query.value = ''
})
watch(query, (q) => {
  if (q) {
    void search(q)
    return
  }
  latestSearch.begin()
  found.value = null
  foundFor.value = ''
  searchError.value = null
  loadMissing()
})

// The page renders rows as plain DOM, so a bound keeps a folder of tens of thousands of entries
// from freezing the tab; the notice tells the operator to narrow the filter or collapse folders.
const MAX_ROWS = 1000

function isOpen(path: string) {
  return openDirs.value[path] === true
}

function toggle(entry: WorkspaceEntry) {
  const opening = !isOpen(entry.path)
  openDirs.value[entry.path] = opening
  if (opening && !query.value && entry.children === null) void loadFolder(entry.path)
}

// An open folder whose entries are on their way.
function isPending(entry: WorkspaceEntry) {
  return !query.value && entry.kind === 'dir' && entry.children === null && isOpen(entry.path)
}

type SortKey = 'name' | 'modified' | 'size'
const sortBy = ref<SortKey>('name')
const sortDir = ref<'asc' | 'desc'>('asc')

// The first click sorts the way an operator scans each column: A to Z, newest, largest.
function toggleSort(key: SortKey) {
  if (sortBy.value === key) {
    sortDir.value = sortDir.value === 'asc' ? 'desc' : 'asc'
    return
  }
  sortBy.value = key
  sortDir.value = key === 'name' ? 'asc' : 'desc'
}

function sortArrow(key: SortKey) {
  if (sortBy.value !== key) return ''
  return sortDir.value === 'asc' ? '↑' : '↓'
}

function ariaSort(key: SortKey) {
  if (sortBy.value !== key) return 'none'
  return sortDir.value === 'asc' ? 'ascending' : 'descending'
}

// The server sends each folder's folders first and each group A to Z, so that order is Name A to Z
// as it stands; a stable sort keeps it among entries of equal size or time.
function ordered(entries: WorkspaceEntry[]): WorkspaceEntry[] {
  const key = sortBy.value
  if (key === 'name' && sortDir.value === 'asc') return entries
  const dirs = entries.filter(entry => entry.kind === 'dir')
  const files = entries.filter(entry => entry.kind !== 'dir')
  if (key === 'name') return [...dirs.reverse(), ...files.reverse()]
  const sign = sortDir.value === 'asc' ? 1 : -1
  // A folder not counted yet sorts after the counted ones either way.
  const by = (a: WorkspaceEntry, b: WorkspaceEntry) => {
    const x = a[key]
    const y = b[key]
    if (x === null || y === null) return (x === null ? 1 : 0) - (y === null ? 1 : 0)
    return sign * (x - y)
  }
  return [...dirs.sort(by), ...files.sort(by)]
}

const NOT_COUNTED = '…'

function modifiedLabel(entry: WorkspaceEntry) {
  return entry.modified === null ? NOT_COUNTED : formatDateTime(new Date(entry.modified).toISOString())
}

function sizeLabel(size: number | null) {
  return size === null ? NOT_COUNTED : formatSize(size)
}

// A filtered folder is shown open, since collapsing it would hide the very match that keeps it visible.
function isShownOpen(path: string) {
  return query.value ? true : isOpen(path)
}

// The matches for the query on screen, or none while that query's search is on its way.
const shownMatches = computed(() => query.value && foundFor.value === query.value ? found.value : null)
const searching = computed(() => !!query.value && foundFor.value !== query.value)

// Loops rather than spreads: a spread of a large subtree's rows is quadratic and can overflow
// the call stack.
const allRows = computed<Row[]>(() => {
  const out: Row[] = []
  const walk = (list: WorkspaceEntry[], depth: number) => {
    for (const entry of ordered(list)) {
      out.push({ entry, depth })
      if (entry.kind === 'dir' && entry.children && isShownOpen(entry.path)) walk(entry.children, depth + 1)
    }
  }
  walk((query.value ? shownMatches.value?.entries : listing.value?.entries) ?? [], 0)
  return out
})

const rows = computed<Row[]>(() => allRows.value.length > MAX_ROWS ? allRows.value.slice(0, MAX_ROWS) : allRows.value)
const hiddenRows = computed(() => Math.max(0, allRows.value.length - MAX_ROWS))

const capNotice = computed(() => {
  const matches = shownMatches.value
  if (matches && matches.matches > matches.shown) {
    return `Showing the first ${matches.shown.toLocaleString()} of ${matches.matches.toLocaleString()} matches. Narrow the filter to see the rest.`
  }
  if (!hiddenRows.value) return ''
  const rest = query.value ? 'Narrow the filter to see the rest.' : 'Collapse folders or use the filter to see the rest.'
  return `Showing the first ${MAX_ROWS.toLocaleString()} of ${allRows.value.length.toLocaleString()} rows. ${rest}`
})

// The header's total: the search's while one shows, since a poll then refreshes the search only.
const total = computed(() => shownMatches.value?.total ?? listing.value?.total ?? null)
const status = computed(() => {
  if (loading.value) return 'Loading…'
  return counting.value ? 'Counting sizes…' : ''
})
const listError = computed(() => error.value ?? (query.value ? searchError.value : null))

// Colour and icon move together so the kind is readable without the colour.
const STYLE_CLASS = {
  dir: 'text-sky-700 dark:text-sky-400',
  text: 'text-emerald-700 dark:text-emerald-400',
  binary: 'text-amber-700 dark:text-amber-400',
} as const

function styleOf(entry: WorkspaceEntry) {
  return workspaceEntryStyle(entry.kind, entry.name)
}

// (3) Per-row actions: download and delete.

// A link rather than a fetch, so the browser owns the save dialog and honours the filename the
// server sends; each segment is encoded so a '#' or '?' in a name survives the round trip.
function downloadHref(entry: WorkspaceEntry) {
  const encoded = entry.path.split('/').map(encodeURIComponent).join('/')
  return `/api/agents/${props.agentId}/workspace-download/${encoded}`
}

// The archive's name comes from the server's Content-Disposition, which carries the agent name
// this component never sees.
const backupHref = computed(() => `/api/agents/${props.agentId}/workspace-backup`)

const { mutate, errorDetails: deleteError } = useApiMutation()
const pendingDelete = ref<string | null>(null)

// A folder delete takes the whole subtree, so the label says so rather than leaving it to the icon.
function deleteLabel(entry: WorkspaceEntry) {
  return entry.kind === 'dir'
    ? `Delete folder ${entry.name} and everything in it`
    : `Delete ${entry.name}`
}

function deleteUrl(id: number, path: string) {
  return `/api/agents/${id}/workspace-tree/${path.split('/').map(encodeURIComponent).join('/')}`
}

// The run in flight or the last one, entry by entry, so the operator sees each one go and what is left.
type RunState = 'queued' | 'deleting' | 'deleted' | 'failed'
interface DeleteRun { seq: number, active: boolean, items: Array<{ entry: WorkspaceEntry, state: RunState }> }
const run = shallowRef<DeleteRun | null>(null)
let runSeq = 0
const runLog = ref<HTMLElement | null>(null)

const progress = computed(() => {
  const current = run.value
  if (!current?.active) return null
  return {
    done: current.items.filter(item => item.state === 'deleted').length,
    total: current.items.length,
    current: current.items.find(item => item.state === 'deleting')?.entry.path ?? '',
  }
})

const notice = computed(() => {
  const finished = run.value
  if (!finished || finished.active) return null
  const deleted = finished.items.filter(item => item.state === 'deleted').map(item => item.entry)
  const failed = finished.items.find(item => item.state === 'failed')
  // With nothing deleted, the error alert alone says what happened.
  if (failed) return deleted.length ? `Deleted ${deleted.length} of ${finished.items.length}; stopped at ${displayPath(failed.entry)}.` : null
  return deleted.length === 1 ? `Deleted ${displayPath(deleted[0]!)}.` : `Deleted ${countPhrase(deleted)}.`
})

const RUN_STATE_LABEL: Record<RunState, string> = { queued: 'waiting', deleting: 'deleting…', deleted: 'deleted', failed: 'failed' }

function runStateLabel(state: RunState, active: boolean) {
  return state === 'queued' && !active ? 'not deleted' : RUN_STATE_LABEL[state]
}

// Keeps the entry in flight in view inside the log's own scroll box, without scrolling the page.
function scrollLogToCurrent() {
  const box = runLog.value
  const current = box?.querySelector<HTMLElement>('[data-state="deleting"]')
  if (box && current) box.scrollTop = current.offsetTop - box.clientHeight / 2
}

// Drops `gone` and its size from every folder above it and from the total, so the list shows the
// delete at once; the re-read after the run then replaces it with the server's view. A folder
// above it counts its size whether or not that folder's entries are loaded. A size not counted on
// either side stays as it was until that re-read.
function withoutEntry<T extends WorkspaceListing>(tree: T, gone: WorkspaceEntry): T {
  const less = (size: number | null) => (size === null || gone.size === null ? size : size - gone.size)
  const prune = (list: WorkspaceEntry[]): WorkspaceEntry[] => {
    const out: WorkspaceEntry[] = []
    for (const entry of list) {
      if (entry.path === gone.path) continue
      if (gone.path.startsWith(`${entry.path}/`)) {
        out.push({ ...entry, size: less(entry.size), children: entry.children && prune(entry.children) })
      }
      else {
        out.push(entry)
      }
    }
    return out
  }
  return { ...tree, entries: prune(tree.entries), total: less(tree.total) }
}

function plural(count: number, noun: string) {
  return `${count} ${noun}${count === 1 ? '' : 's'}`
}

function countPhrase(entries: WorkspaceEntry[]) {
  const folders = entries.filter(entry => entry.kind === 'dir').length
  const files = entries.length - folders
  return [files ? plural(files, 'file') : '', folders ? plural(folders, 'folder') : ''].filter(Boolean).join(' and ')
}

function displayPath(entry: WorkspaceEntry) {
  return entry.kind === 'dir' ? `${entry.path}/` : entry.path
}

// One at a time, stopping at the first refusal, so the alert names the entry that failed and
// everything after it stays ticked for a retry.
async function runDeletes(id: number, entries: WorkspaceEntry[]) {
  const seq = ++runSeq
  run.value = { seq, active: true, items: entries.map(entry => ({ entry, state: 'queued' as RunState })) }
  // An agent switch drops the run, and its remaining requests then mark nothing.
  const mark = (index: number, state: RunState) => {
    const current = run.value
    if (current?.seq !== seq) return
    run.value = { ...current, items: current.items.map((item, i) => i === index ? { ...item, state } : item) }
  }
  const deleted: WorkspaceEntry[] = []
  for (const [index, entry] of entries.entries()) {
    mark(index, 'deleting')
    void nextTick(scrollLogToCurrent)
    if (await mutate(deleteUrl(id, entry.path), { method: 'DELETE' }) === null) {
      mark(index, 'failed')
      break
    }
    mark(index, 'deleted')
    deleted.push(entry)
    if (props.agentId !== id) continue
    if (listing.value) listing.value = withoutEntry(listing.value, entry)
    if (found.value) found.value = withoutEntry(found.value, entry)
    if (selected.value.has(entry.path)) untick(entry.path)
  }
  if (run.value?.seq === seq) run.value = { ...run.value, active: false }
  if (props.agentId !== id) return
  // Before the re-read, which takes seconds on a large workspace: the run is over now.
  if (deleted.length === entries.length) stopSelecting()
  if (deleted.length) await refresh()
}

function dismissRun() {
  if (!run.value?.active) run.value = null
}

async function confirmDelete(entry: WorkspaceEntry) {
  const id = props.agentId
  if (!id) return
  await runDeletes(id, [entry])
  pendingDelete.value = null
}

// (4) Bulk delete: tick entries, then delete them in one confirmed run.
const { confirm } = useConfirm()
const selectAllId = useId()
const selecting = ref(false)
// Keyed by path, and never holding an entry under a held folder: the folder's DELETE takes it,
// and a second DELETE for it would 404 and stop the run. So the size is the count of requests.
const selected = shallowRef(new Map<string, WorkspaceEntry>())

function hasHeldAncestor(path: string, held: Map<string, WorkspaceEntry>) {
  for (let i = path.indexOf('/'); i !== -1; i = path.indexOf('/', i + 1)) {
    if (held.has(path.slice(0, i))) return true
  }
  return false
}

function isCovered(path: string) {
  return hasHeldAncestor(path, selected.value)
}

function isTicked(path: string) {
  return selected.value.has(path) || isCovered(path)
}

function startSelecting() {
  pendingDelete.value = null
  run.value = null
  selected.value = new Map()
  selecting.value = true
}

function stopSelecting() {
  selecting.value = false
  selected.value = new Map()
}

function withEntries(entries: WorkspaceEntry[]) {
  const next = new Map(selected.value)
  for (const entry of entries) next.set(entry.path, entry)
  for (const path of next.keys()) {
    if (hasHeldAncestor(path, next)) next.delete(path)
  }
  return next
}

// The operator's own change to the ticks retires a finished run's log, bringing the tally back.
function setSelection(next: Map<string, WorkspaceEntry>) {
  selected.value = next
  dismissRun()
}

function untick(path: string) {
  const next = new Map(selected.value)
  next.delete(path)
  setSelection(next)
}

function toggleEntry(entry: WorkspaceEntry) {
  if (selected.value.has(entry.path)) untick(entry.path)
  else setSelection(withEntries([entry]))
}

// Under a filter, only rows that match by their own name: a folder shown just to lead to a match
// would take every file inside it that does not match.
const selectableRows = computed(() => rows.value.filter(row =>
  !row.entry.protected && (!query.value || row.entry.name.toLowerCase().includes(query.value))))
const allTicked = computed(() =>
  selectableRows.value.length > 0 && selectableRows.value.every(row => isTicked(row.entry.path)))
const someTicked = computed(() => !allTicked.value && selectableRows.value.some(row => isTicked(row.entry.path)))

function toggleAll() {
  setSelection(allTicked.value ? new Map() : withEntries(selectableRows.value.map(row => row.entry)))
}

// Every tick, listed: one can sit in a collapsed folder or outside the filter, and still goes.
const shownPaths = computed(() => new Set(rows.value.map(row => row.entry.path)))
const tally = computed(() => [...selected.value.values()].map(entry => ({ entry, shown: shownPaths.value.has(entry.path) })))
const hiddenTicks = computed(() => tally.value.filter(item => !item.shown).length)

// True only when the tree has its folder loaded and it is not there: a tick inside a folder
// whose entries are not loaded, as one made in a search can be, is not known to be gone.
function isGone(path: string, entries: WorkspaceEntry[]) {
  let list: WorkspaceEntry[] | null = entries
  for (let end = path.indexOf('/'); ; end = path.indexOf('/', end + 1)) {
    if (!list) return false
    const prefix = end === -1 ? path : path.slice(0, end)
    const hit: WorkspaceEntry | undefined = list.find(entry => entry.path === prefix)
    if (!hit) return true
    if (end === -1) return false
    list = hit.children
  }
}

// What leaves the tree, through a delete or another writer, leaves the selection. A run prunes
// its own deletes as it goes, which spares a walk of the whole tree per entry.
watch(listing, (next) => {
  if (progress.value || !selected.value.size || !next) return
  const kept = new Map([...selected.value].filter(([path]) => !isGone(path, next.entries)))
  if (kept.size !== selected.value.size) selected.value = kept
})

const SUMMARY_NAMES = 10

function deleteSummary(entries: WorkspaceEntry[]) {
  const folders = entries.filter(entry => entry.kind === 'dir').length
  const files = entries.length - folders
  const parts: string[] = []
  if (files) parts.push(plural(files, 'file'))
  if (folders) parts.push(`${plural(folders, 'folder')} with everything in ${folders === 1 ? 'it' : 'them'}`)
  const names = entries.slice(0, SUMMARY_NAMES).map(displayPath)
  if (entries.length > SUMMARY_NAMES) names.push(`…and ${entries.length - SUMMARY_NAMES} more`)
  return `Permanently delete ${parts.join(' and ')}? This cannot be undone.\n\n${names.join('\n')}`
}

async function deleteSelected() {
  const id = props.agentId
  const entries = [...selected.value.values()]
  if (!id || !entries.length) return
  const ok = await confirm({
    title: 'Delete from the workspace',
    message: deleteSummary(entries),
    confirmText: 'Delete',
    variant: 'danger',
  })
  if (!ok) return
  await runDeletes(id, entries)
}

watch(() => props.agentId, () => {
  pendingDelete.value = null
  run.value = null
  stopSelecting()
})
</script>

<template>
  <div
    v-if="agentId"
    class="bg-surface-elevated border border-border"
    data-testid="workspace-manager"
  >
    <div class="px-4 py-2.5 border-b border-border flex items-center justify-between">
      <div class="flex items-center gap-2">
        <span class="text-sm font-medium text-fg-strong">Workspace</span>
        <span
          v-if="status"
          class="text-xs text-fg-muted"
          data-testid="workspace-status"
        >{{ status }}</span>
      </div>
      <div class="flex items-center gap-3">
        <template v-if="listing && selecting">
          <button
            type="button"
            class="px-2 py-0.5 border border-input bg-transparent text-xs text-fg-muted hover:text-fg-strong disabled:opacity-40 transition-colors"
            :disabled="!!progress"
            data-testid="workspace-select-cancel"
            @click="stopSelecting"
          >
            Cancel
          </button>
          <button
            type="button"
            class="px-2 py-0.5 border-0 bg-red-700 text-white text-xs font-medium hover:bg-red-600 disabled:opacity-40 transition-colors"
            :disabled="!selected.size || !!progress"
            data-testid="workspace-delete-selected"
            @click="deleteSelected"
          >
            {{ progress ? 'Deleting…' : `Delete ${selected.size || ''}`.trim() }}
          </button>
        </template>
        <template v-else-if="listing">
          <button
            type="button"
            class="inline-flex items-center gap-1 border-0 bg-transparent p-0 text-xs text-fg-muted hover:text-fg-strong disabled:opacity-40 transition-colors"
            title="Tick several files and folders, then delete them together"
            :disabled="!!progress"
            data-testid="workspace-select"
            @click="startSelecting"
          >
            <CheckCircleIcon
              class="w-4 h-4"
              aria-hidden="true"
            />
            Select
          </button>
          <a
            :href="backupHref"
            download
            class="inline-flex items-center gap-1 text-xs text-fg-muted hover:text-fg-strong transition-colors"
            title="Download the whole workspace as a zip, Standing Orders included"
            data-testid="workspace-backup"
          >
            <ArchiveBoxArrowDownIcon
              class="w-4 h-4"
              aria-hidden="true"
            />
            Back up
          </a>
        </template>
        <!-- As wide as "Total 9999.9 GB", so a count landing moves nothing beside the total. -->
        <span
          v-if="listing"
          class="min-w-[15ch] text-right text-xs font-mono tabular-nums text-fg-muted"
          data-testid="workspace-total"
        >Total {{ sizeLabel(total) }}</span>
      </div>
    </div>

    <p class="px-4 py-2 text-xs text-fg-muted">
      Everything on disk under this agent's workspace. The Standing Orders files are listed
      but protected; edit them in the editor above.
    </p>

    <div
      v-if="listing"
      class="px-4 pb-2"
    >
      <div class="relative">
        <input
          v-model="filter"
          type="search"
          name="workspace-filter"
          aria-label="Filter files and folders"
          class="w-full rounded border border-border bg-transparent px-2.5 py-1.5 pr-8 text-sm text-fg-primary placeholder:text-fg-muted [&::-webkit-search-cancel-button]:appearance-none"
          placeholder="Filter files and folders…"
          autocomplete="off"
          data-testid="workspace-filter"
        >
        <button
          v-if="filter"
          type="button"
          class="absolute right-1.5 top-1/2 -translate-y-1/2 border-0 bg-transparent p-1 text-fg-muted hover:text-fg-strong"
          aria-label="Clear filter"
          data-testid="workspace-filter-clear"
          @click="filter = ''"
        >
          <XMarkIcon
            class="w-4 h-4"
            aria-hidden="true"
          />
        </button>
      </div>
      <label
        v-if="selecting"
        :for="selectAllId"
        class="mt-2 flex w-fit items-center gap-2 text-xs text-fg-muted cursor-pointer"
      >
        <input
          :id="selectAllId"
          type="checkbox"
          class="w-3.5 h-3.5 accent-red-500 cursor-pointer"
          :checked="allTicked"
          :indeterminate="someTicked"
          :disabled="!selectableRows.length || !!progress"
          data-testid="workspace-select-all"
          @change="toggleAll"
        >
        {{ query ? 'Select all matching' : 'Select all' }}
      </label>
    </div>

    <div
      class="px-4 text-xs text-fg-muted"
      :class="run ? 'pb-2' : ''"
    >
      <div class="flex items-start gap-2">
        <div
          role="status"
          class="min-w-0 flex-1"
          data-testid="workspace-delete-status"
        >
          <p
            v-if="progress"
            class="flex items-center gap-2 min-w-0"
          >
            <span
              class="inline-block w-3 h-3 shrink-0 border-2 border-current border-t-transparent rounded-full animate-spin"
              aria-hidden="true"
            />
            <span class="truncate">
              {{ progress.total > 1 ? `Deleting ${progress.done + 1} of ${progress.total}:` : 'Deleting' }}
              <span class="font-mono">{{ progress.current }}</span>
            </span>
          </p>
          <p v-else-if="notice">
            {{ notice }}
          </p>
        </div>
        <button
          v-if="run && !run.active"
          type="button"
          class="shrink-0 border-0 bg-transparent p-0 text-xs text-fg-muted underline hover:text-fg-strong"
          data-testid="workspace-delete-dismiss"
          @click="dismissRun"
        >
          Dismiss
        </button>
      </div>
      <div
        v-if="progress && progress.total > 1"
        class="mt-1.5 h-1 bg-muted overflow-hidden"
        aria-hidden="true"
      >
        <div
          class="h-full bg-red-600 transition-[width]"
          :style="{ width: `${(progress.done / progress.total) * 100}%` }"
        />
      </div>
    </div>

    <!-- The run's log: each entry with its state, kept after the run so the operator can check it. -->
    <ul
      v-if="run && run.items.length > 1"
      ref="runLog"
      class="relative mx-4 mb-2 max-h-40 overflow-y-auto border border-border py-1"
      data-testid="workspace-delete-log"
    >
      <li
        v-for="item in run.items"
        :key="item.entry.path"
        class="flex items-center gap-2 px-2 py-0.5 text-xs"
        :data-state="item.state"
        :data-testid="`ws-log-${item.entry.path}`"
      >
        <span
          v-if="item.state === 'deleting'"
          class="inline-block w-3 h-3 shrink-0 border-2 border-current border-t-transparent rounded-full animate-spin text-fg-muted"
          aria-hidden="true"
        />
        <CheckIcon
          v-else-if="item.state === 'deleted'"
          class="w-3 h-3 shrink-0 text-emerald-700 dark:text-emerald-400"
          aria-hidden="true"
        />
        <XMarkIcon
          v-else-if="item.state === 'failed'"
          class="w-3 h-3 shrink-0 text-danger"
          aria-hidden="true"
        />
        <span
          v-else
          class="w-3 shrink-0"
          aria-hidden="true"
        />
        <span
          class="truncate font-mono"
          :class="item.state === 'deleted' ? 'text-fg-muted line-through' : 'text-fg-primary'"
        >{{ displayPath(item.entry) }}</span>
        <span
          class="ml-auto shrink-0"
          :class="item.state === 'failed' ? 'text-danger' : 'text-fg-muted'"
          data-role="state"
        >{{ runStateLabel(item.state, run.active) }}</span>
      </li>
    </ul>
    <div
      v-else-if="selecting && selected.size"
      class="mx-4 mb-2 border border-border"
      data-testid="workspace-selection"
    >
      <!-- Every tick, listed, so one hidden by the filter or a collapsed folder is never a surprise. -->
      <p
        class="px-2 pt-1.5 pb-1 text-xs text-fg-muted"
        data-testid="workspace-selection-summary"
      >
        {{ selected.size }} selected{{ hiddenTicks ? `, ${hiddenTicks} hidden from the list below` : '' }}
      </p>
      <ul class="max-h-40 overflow-y-auto pb-1">
        <li
          v-for="item in tally"
          :key="item.entry.path"
          class="flex items-center gap-2 px-2 py-0.5 text-xs"
          :data-testid="`ws-tally-${item.entry.path}`"
        >
          <span class="truncate font-mono text-fg-primary">{{ displayPath(item.entry) }}</span>
          <span
            v-if="item.entry.kind === 'dir'"
            class="shrink-0 text-fg-muted"
          >with everything in it</span>
          <span
            v-if="!item.shown"
            class="shrink-0 rounded px-1 bg-muted text-xs uppercase tracking-wide text-fg-muted"
            title="Filtered out, or inside a collapsed folder"
          >hidden</span>
          <button
            type="button"
            class="ml-auto shrink-0 border-0 bg-transparent p-0.5 text-fg-muted hover:text-fg-strong disabled:opacity-40"
            :aria-label="`Untick ${displayPath(item.entry)}`"
            :disabled="!!progress"
            :data-testid="`ws-untick-${item.entry.path}`"
            @click="untick(item.entry.path)"
          >
            <XMarkIcon
              class="w-3.5 h-3.5"
              aria-hidden="true"
            />
          </button>
        </li>
      </ul>
    </div>

    <ApiErrorAlert
      v-if="deleteError"
      :error="deleteError"
      class="px-4 pb-3"
    />

    <ApiErrorAlert
      v-if="expandError"
      :error="expandError"
      class="px-4 pb-3"
    />

    <!-- Where the rows failed too, their alert says why. -->
    <ApiErrorAlert
      v-if="countError && !error"
      :error="countError"
      class="px-4 pb-3"
    />

    <ApiErrorAlert
      v-if="listError"
      :error="listError"
      class="px-4 pb-3"
    />

    <p
      v-else-if="listing && rows.length === 0"
      class="px-4 pb-3 text-sm text-fg-muted italic"
      data-testid="workspace-empty"
    >
      {{ query ? (searching ? 'Searching…' : 'Nothing matches the filter.') : 'The workspace is empty.' }}
    </p>

    <div
      v-else
      class="pb-2"
    >
      <!-- A bounded viewport: the page keeps its shape however large the workspace grows. -->
      <div
        role="table"
        aria-label="Workspace files"
        class="max-h-[32rem] overflow-y-auto border-t border-border"
        data-testid="workspace-scroll"
        @pointerenter="pointerInList = true"
        @pointerleave="onPointerLeave"
        @focusin="onFocusIn"
        @focusout="onFocusOut"
      >
        <div
          role="row"
          class="sticky top-0 z-10 flex items-center gap-2 pl-3 pr-3 py-1 border-b border-border bg-surface-elevated text-xs text-fg-muted"
          data-testid="workspace-columns"
        >
          <span
            role="columnheader"
            class="flex-1 min-w-0 max-sm:min-w-36"
            :aria-sort="ariaSort('name')"
          >
            <button
              type="button"
              class="inline-flex items-center gap-1 border-0 bg-transparent p-0 hover:text-fg-strong transition-colors"
              :class="sortBy === 'name' ? 'text-fg-strong' : ''"
              data-testid="workspace-sort-name"
              @click="toggleSort('name')"
            >
              Name <span
                v-if="sortArrow('name')"
                aria-hidden="true"
              >{{ sortArrow('name') }}</span>
            </button>
          </span>
          <span
            role="columnheader"
            class="w-48 shrink-0 text-right max-sm:hidden"
            :aria-sort="ariaSort('modified')"
          >
            <button
              type="button"
              class="inline-flex items-center gap-1 border-0 bg-transparent p-0 hover:text-fg-strong transition-colors"
              :class="sortBy === 'modified' ? 'text-fg-strong' : ''"
              data-testid="workspace-sort-modified"
              @click="toggleSort('modified')"
            >
              Modified <span
                v-if="sortArrow('modified')"
                aria-hidden="true"
              >{{ sortArrow('modified') }}</span>
            </button>
          </span>
          <span
            role="columnheader"
            class="w-20 shrink-0 text-right"
            :aria-sort="ariaSort('size')"
          >
            <button
              type="button"
              class="inline-flex items-center gap-1 border-0 bg-transparent p-0 hover:text-fg-strong transition-colors"
              :class="sortBy === 'size' ? 'text-fg-strong' : ''"
              data-testid="workspace-sort-size"
              @click="toggleSort('size')"
            >
              Size <span
                v-if="sortArrow('size')"
                aria-hidden="true"
              >{{ sortArrow('size') }}</span>
            </button>
          </span>
          <span
            role="columnheader"
            class="min-w-12 shrink-0"
          ><span class="sr-only">Actions</span></span>
        </div>
        <div
          v-for="row in rows"
          :key="row.entry.path"
          role="row"
          class="flex max-sm:flex-wrap items-center gap-2 pr-3 py-1 hover:bg-muted/50 transition-colors"
          :class="progress?.current === row.entry.path ? 'opacity-50' : ''"
          :style="{ paddingLeft: `${12 + row.depth * 16}px` }"
          :data-testid="`ws-row-${row.entry.path}`"
        >
          <!-- Below sm the "protected" badge wraps under a name that needs the room, rather than squeezing it to a letter. -->
          <span
            role="cell"
            class="flex max-sm:flex-wrap items-center gap-2 min-w-0 max-sm:min-w-36 flex-1"
          >
            <template v-if="selecting">
              <input
                v-if="!row.entry.protected"
                type="checkbox"
                class="w-3.5 h-3.5 shrink-0 accent-red-500 cursor-pointer disabled:cursor-default"
                :checked="isTicked(row.entry.path)"
                :disabled="!!progress || isCovered(row.entry.path)"
                :title="isCovered(row.entry.path) ? 'Deleted with its folder' : undefined"
                :aria-label="`Select ${row.entry.name}`"
                :data-testid="`ws-select-${row.entry.path}`"
                @change="toggleEntry(row.entry)"
              >
              <span
                v-else
                class="w-3.5 shrink-0"
                aria-hidden="true"
              />
            </template>
            <button
              v-if="row.entry.kind === 'dir'"
              type="button"
              class="flex items-center gap-1.5 min-w-0 flex-1 max-sm:basis-auto text-left text-fg-primary bg-transparent border-0"
              :aria-expanded="isShownOpen(row.entry.path)"
              :aria-busy="isPending(row.entry) || undefined"
              @click="toggle(row.entry)"
            >
              <ChevronRightIcon
                class="w-3 h-3 shrink-0 text-fg-muted transition-transform"
                :class="isShownOpen(row.entry.path) ? 'rotate-90' : ''"
                aria-hidden="true"
              />
              <FolderIcon
                class="w-4 h-4 shrink-0"
                :class="STYLE_CLASS.dir"
                aria-hidden="true"
              />
              <span
                class="truncate text-sm font-mono"
                :class="STYLE_CLASS.dir"
                data-kind="dir"
              >{{ row.entry.name }}</span>
              <span
                v-if="isPending(row.entry)"
                class="inline-block w-3 h-3 shrink-0 border-2 border-current border-t-transparent rounded-full animate-spin text-fg-muted"
                :data-testid="`ws-pending-${row.entry.path}`"
                aria-hidden="true"
              />
            </button>
            <span
              v-else
              class="flex items-center gap-1.5 min-w-0 flex-1 max-sm:basis-auto text-fg-primary"
            >
              <span
                class="w-3 shrink-0"
                aria-hidden="true"
              />
              <component
                :is="styleOf(row.entry) === 'text' ? DocumentTextIcon : DocumentIcon"
                class="w-4 h-4 shrink-0"
                :class="STYLE_CLASS[styleOf(row.entry)]"
                aria-hidden="true"
              />
              <span
                class="truncate text-sm font-mono"
                :class="STYLE_CLASS[styleOf(row.entry)]"
                :data-kind="styleOf(row.entry)"
              >{{ row.entry.name }}</span>
            </span>

            <span
              v-if="row.entry.protected"
              class="shrink-0 rounded px-1.5 py-0.5 text-xs uppercase tracking-wide bg-muted text-fg-muted"
              title="A Standing Orders file: listed, never deleted"
              :data-testid="`ws-protected-${row.entry.path}`"
            >protected</span>
          </span>

          <span
            role="cell"
            class="w-48 shrink-0 text-right text-xs font-mono tabular-nums text-fg-muted max-sm:hidden"
            :data-testid="`ws-modified-${row.entry.path}`"
            :aria-label="row.entry.modified === null ? 'Not counted yet' : undefined"
          >{{ modifiedLabel(row.entry) }}</span>

          <span
            role="cell"
            class="w-20 shrink-0 text-right text-xs font-mono tabular-nums text-fg-muted"
            :data-testid="`ws-size-${row.entry.path}`"
            :aria-label="row.entry.size === null ? 'Not counted yet' : undefined"
          >{{ sizeLabel(row.entry.size) }}</span>

          <!-- (3) Per-row actions area: download, then delete. Its minimum width keeps the
               columns above lined up on rows that show no delete button. -->
          <span
            role="cell"
            class="flex items-center gap-1 min-w-12 shrink-0"
            :data-testid="`ws-actions-${row.entry.path}`"
          >
            <a
              :href="downloadHref(row.entry)"
              download
              class="w-6 h-6 inline-flex items-center justify-center text-fg-muted hover:text-fg-strong transition-colors"
              :title="row.entry.kind === 'dir' ? 'Download this folder as a zip' : 'Download this file'"
              :aria-label="`Download ${row.entry.name}`"
              :data-testid="`ws-download-${row.entry.path}`"
            >
              <ArrowDownTrayIcon
                class="w-4 h-4"
                aria-hidden="true"
              />
            </a>
            <span
              v-if="progress?.current === row.entry.path"
              class="inline-flex items-center gap-1 text-xs text-fg-muted"
              :data-testid="`ws-deleting-${row.entry.path}`"
            >
              <span
                class="inline-block w-3 h-3 border-2 border-current border-t-transparent rounded-full animate-spin"
                aria-hidden="true"
              />
              Deleting…
            </span>
            <template v-else-if="!row.entry.protected && !selecting">
              <template v-if="pendingDelete === row.entry.path">
                <button
                  type="button"
                  class="rounded border border-border bg-transparent px-1.5 py-0.5 text-xs text-danger"
                  :aria-label="`Confirm: ${deleteLabel(row.entry)}`"
                  :data-testid="`ws-delete-confirm-${row.entry.path}`"
                  @click="confirmDelete(row.entry)"
                >Confirm</button>
                <button
                  type="button"
                  class="rounded border border-border bg-transparent px-1.5 py-0.5 text-xs text-fg-muted"
                  :aria-label="`Cancel: ${deleteLabel(row.entry)}`"
                  :data-testid="`ws-delete-cancel-${row.entry.path}`"
                  @click="pendingDelete = null"
                >Cancel</button>
              </template>
              <button
                v-else
                type="button"
                class="border-0 bg-transparent p-0.5 text-fg-muted hover:text-danger disabled:opacity-40"
                :aria-label="deleteLabel(row.entry)"
                :title="deleteLabel(row.entry)"
                :disabled="!!progress"
                :data-testid="`ws-delete-${row.entry.path}`"
                @click="pendingDelete = row.entry.path"
              >
                <TrashIcon
                  class="w-4 h-4"
                  aria-hidden="true"
                />
              </button>
            </template>
          </span>
        </div>
      </div>
      <p
        v-if="capNotice"
        class="px-4 pt-2 text-xs text-fg-muted"
        data-testid="workspace-row-cap"
      >
        {{ capNotice }}
      </p>
    </div>
  </div>
</template>
