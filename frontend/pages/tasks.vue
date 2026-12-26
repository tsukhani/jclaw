<script setup lang="ts">
import type { Agent, ApiErrorDetails, Task, TaskRunView, TaskRunMessageView, TranscriptSearchHit, TaskStats, RecentRunView, SubagentRunView } from '~/types/api'
import { agentIdForFilter } from '~/utils/agent-filter'
import {
  ArrowDownIcon,
  ArrowPathIcon,
  ArrowUpIcon,
  CalendarDaysIcon,
  CheckIcon,
  ChevronRightIcon,
  ClipboardDocumentCheckIcon,
  NoSymbolIcon,
  PauseIcon,
  PencilSquareIcon,
  PlayIcon,
  PlusIcon,
  StopIcon,
  TableCellsIcon,
  TrashIcon,
  XMarkIcon,
} from '@heroicons/vue/24/outline'

// JCLAW-304: FilterBar-driven state. The legacy status/type select refs
// stay as live refs so the table's existing computed paths (e.g. the
// status-pill renderer and the calendar's per-fire projection) keep
// working unchanged — onFiltersChanged keeps them in sync with the bar.
const statusFilter = ref('')
const typeFilter = ref('')
const qFilter = ref('')
const agentFilter = ref('')

const hasActiveFilters = computed(() => !!(qFilter.value || statusFilter.value || typeFilter.value || agentFilter.value))

interface Filter { key: string, value: string }
function onFiltersChanged(filters: Filter[]) {
  // Rehydrate each watched filter ref from the bar's emitted state.
  // Missing keys reset to empty string so removing a chip clears the
  // backend predicate, not leaves it stale.
  qFilter.value = filters.find(f => f.key === 'q')?.value ?? ''
  statusFilter.value = filters.find(f => f.key === 'status')?.value ?? ''
  typeFilter.value = filters.find(f => f.key === 'type')?.value ?? ''
  agentFilter.value = filters.find(f => f.key === 'agent')?.value ?? ''
  // Transcript search rides the same bar via a `transcript:` token (distinct
  // Lucene scope: task_run_message bodies, not the task name/description that
  // `q:` searches). A non-empty token runs the search and shows the hit panel;
  // removing the chip clears it. Multi-word queries are quoted in the bar
  // (transcript:"send the invoice") only to keep the value whole: the backend
  // requires every word, each by its beginning, and has no operators or phrases.
  const tq = filters.find(f => f.key === 'transcript')?.value ?? ''
  transcriptQuery.value = tq
  if (tq) void searchTranscripts()
  else clearTranscriptSearch()
}

// Two layouts: dense table (default) and a navigable calendar (month / week /
// day granularity). Persisted to the URL so refresh / back-forward / shareable
// links keep the same view.
type View = 'table' | 'calendar'
const route = useRoute()
const router = useRouter()
const view = computed<View>({
  get() {
    return route.query.view === 'calendar' ? 'calendar' : 'table'
  },
  set(v: View) {
    router.replace({ query: { ...route.query, view: v === 'table' ? undefined : v } }).catch(() => {})
  },
})

// GET /api/tasks filters by agentId, so the agent: token's name resolves to an id here.
const { data: agentList } = await useFetch<Agent[]>('/api/agents', { default: () => [] })
const filterAgentId = computed(() => agentFilter.value ? agentIdForFilter(agentFilter.value, agentList.value) : undefined)

const url = computed(() => {
  const params = new URLSearchParams()
  // JCLAW-304: q is the FTS keyword; backend resolves it against the
  // TASK Lucene scope (name + description virtual doc) and intersects
  // with the equality predicates below.
  if (qFilter.value) params.set('q', qFilter.value)
  if (statusFilter.value) params.set('status', statusFilter.value)
  if (typeFilter.value) params.set('type', typeFilter.value)
  if (filterAgentId.value != null) params.set('agentId', String(filterAgentId.value))
  // Reminders live on their own /reminders page (different mental model:
  // personal nudges vs background automation). Filter them out here so
  // the Tasks list stays focused on automation work.
  params.set('excludePayloadType', 'reminder')
  params.set('limit', '50')
  return `/api/tasks?${params}`
})

const { data: fetchedTasks, refresh, status: tasksStatus, error: tasksError } = await useFetch<Task[]>(url)
// An agent: name no agent has lists nothing. Its request still goes out, unfiltered, and useFetch's
// `enabled` would not do instead: it keeps the stale rows, and clearing the chip leaves the URL as it
// was, so nothing would refetch them.
const tasks = computed(() => filterAgentId.value === null ? [] : fetchedTasks.value)
// JCLAW-22 (slice K): dashboard KPI aggregate. Refetched live on task
// lifecycle events (see scheduleLiveRefresh) so the counts stay current.
// Exclude reminders so the KPI strip matches this page's table (which passes
// excludePayloadType=reminder) and the dashboard Tasks tile; reminder counts +
// run KPIs live on /reminders. Without this, a pending reminder showed as
// "Pending 1" here while never appearing in the list below.
const { data: stats, refresh: refreshStats, error: statsError } = await useFetch<TaskStats>('/api/tasks/stats?excludePayloadType=reminder')
// Why the list or the KPI strip did not load, rendered above the table.
const listError = computed(() => {
  const e = tasksError.value ?? statsError.value
  return e ? apiErrorDetails(e) : null
})
// JCLAW-440: the calendar view (month/week/day grids, fire projection, run
// blocks) moved to the shared <ScheduleCalendar> component, which owns its own
// range state + runs fetch. This page just renders it in the calendar view.
const { mutate, errorDetails: rowActionError } = useApiMutation()
const { confirm } = useConfirm()

// Every operator action that moves a task between KPI tiles calls this, not a
// bare refresh(): the strip refetches itself only on a fire lifecycle event
// (scheduleLiveRefresh), and no operator action emits one. Pausing a task
// redrew its row as PAUSED while the Paused and Active tiles kept their
// pre-click numbers — found in UAT, and the same gap applied to cancel,
// re-enable, retry and delete.
function refreshAll() {
  refresh()
  refreshStats()
}

// JCLAW-259: surface the retention TTL in the page header so operators
// know when terminal tasks will auto-delete. The effective value rides on
// the stats payload (TaskCleanupJob.resolveRetentionDays, resolved
// server-side) — so the default lives only in the backend, the client
// never re-derives it, and there's no separate config fetch that 404s when
// the key is unset. Reactive on visit and on every stats refresh.
const retentionDisplay = computed(() => {
  const days = stats.value?.retentionDays
  if (days == null) return null
  if (days === 0) return 'Retention: disabled — terminal tasks kept forever'
  return `Retention: ${days} day${days === 1 ? '' : 's'}`
})

/**
 * Bulk-select wiring shared with subagents.vue (and the seeded
 * agents.vue pattern). The composable owns selectMode, selectedIds,
 * deletingBulk, enter/exit/toggle/toggleAll, and the confirmation
 * sweep — this page only needs to pin the rows source, the per-id
 * delete endpoint, and the confirm copy.
 */
const {
  selectMode,
  selectedIds,
  deletingBulk,
  bulkError,
  selectableRows,
  enter: enterSelectMode,
  exit: exitSelectMode,
  toggle: toggleSelection,
  toggleAll: toggleSelectAll,
  deleteSelected,
} = useBulkSelect<Task>({
  rows: tasks,
  deleteUrl: id => `/api/tasks/${id}`,
  onComplete: () => refreshAll(),
  confirmCopy: count => ({
    title: 'Delete tasks',
    message: `Permanently delete ${count} task${count === 1 ? '' : 's'} and their run history? This cannot be undone.`,
  }),
})

async function cancelTask(id: number) {
  await mutate(`/api/tasks/${id}/cancel`, { method: 'POST' })
  refreshAll()
}

// Pause/resume — the reversible suspend for recurring tasks. Pause keeps the
// scheduler row (cadence preserved); the backend skips the fire body while
// paused, and resume clears the flag so the next scheduled fire runs.
async function pauseTask(id: number) {
  await mutate(`/api/tasks/${id}/pause`, { method: 'POST' })
  refreshAll()
}

async function resumeTask(id: number) {
  await mutate(`/api/tasks/${id}/resume`, { method: 'POST' })
  refreshAll()
}

// JCLAW-1021: the one way a task's origin rises. Its fires then run dangerous tools
// (exec among them) at operator trust, so the operator confirms having read the steps.
async function trustTask(task: Task) {
  const ok = await confirm({
    title: 'Trust this task?',
    message: `"${task.name}" will run dangerous tools such as exec at operator trust whenever it fires. Only trust a task whose instructions you have read.`,
    confirmText: 'Trust',
  })
  if (!ok) return
  if (await mutate(`/api/tasks/${task.id}/trust`, { method: 'POST' }) === null) return
  refresh()
}

// Re-enable — restore a CANCELLED task's schedule at its next natural fire
// (no immediate run for CRON). The one-off counterpart to resume.
async function reenableTask(id: number) {
  await mutate(`/api/tasks/${id}/reenable`, { method: 'POST' })
  refreshAll()
}

async function retryTask(id: number) {
  await mutate(`/api/tasks/${id}/retry`, { method: 'POST' })
  refreshAll()
}

// Run now — fire a recurring task's next occurrence immediately, out of band.
// The backend reschedules the existing scheduler row to now (TaskSchedulingService
// .runNow), so the cron/interval cadence is untouched; gated to !paused below
// because a paused task's fire body is skipped, which would make this a no-op.
async function runNowTask(id: number) {
  await mutate(`/api/tasks/${id}/run`, { method: 'POST' })
  refreshAll()
}

// Cancel an in-progress run (JCLAW-414). Flips the run's cooperative-cancel
// flag server-side so the agent tool loop bails at its next checkpoint; the
// endpoint marks the run CANCELLED immediately, and the SSE task.* events
// refresh the row so the icon swaps back to the bolt.
async function cancelRunningRun(runId: number) {
  await mutate(`/api/task-runs/${runId}/cancel`, { method: 'POST' })
  refreshAll()
}

// Per-type action model: recurring tasks (CRON/INTERVAL) use Pause/Resume
// (reversible, cadence-preserving); one-off tasks (SCHEDULED/IMMEDIATE) use
// Cancel; any CANCELLED task uses Re-enable to re-arm. isLive = waiting or
// recurring-active (the states a suspend action applies to).
function isRecurring(t: Task): boolean {
  return t.type === 'CRON' || t.type === 'INTERVAL'
}
function isLive(t: Task): boolean {
  return t.status === 'PENDING' || t.status === 'ACTIVE'
}

/**
 * Hard-delete a task — distinct from cancelTask which keeps the row.
 * Always confirms first because the deletion includes every TaskRun
 * and TaskRunMessage under it, and there's no revive path.
 */
async function deleteTask(task: Task) {
  const ok = await confirm({
    title: 'Delete task?',
    message: `"${task.name}" and its run history will be permanently removed. This cannot be undone.`,
    confirmText: 'Delete',
    variant: 'danger',
  })
  if (!ok) return
  await mutate(`/api/tasks/${task.id}`, { method: 'DELETE' })
  refreshAll()
}

// Reset the run-derived KPIs (Runs Today / Success Rate / Avg Duration) by
// deleting terminal run history. In-flight runs and the task definitions
// themselves are kept; scoped to the same excludePayloadType=reminder the
// stats fetch uses so it never touches the Reminders surface.
async function resetStats() {
  const ok = await confirm({
    title: 'Reset task stats?',
    message: 'Permanently delete all completed, failed and cancelled run history (in-flight runs are kept). Runs Today, Success Rate and Avg Duration will reset.',
    confirmText: 'Reset stats',
    variant: 'danger',
  })
  if (!ok) return
  if (await mutate('/api/task-runs/reset?excludePayloadType=reminder', { method: 'POST' }) === null) return
  refreshAll()
  // refreshAll() updates the task list and KPIs, but the per-task
  // RUN HISTORY shown in an expanded panel reads from the runsByTask cache,
  // which still holds the now-deleted terminal rows. Re-pull runs for every
  // task whose history has been loaded so open panels drop the cleared rows
  // (a still-RUNNING run, spared by the reset, correctly remains).
  for (const id of Object.keys(runsByTask)) void loadRuns(Number(id), true)
}

// ── JCLAW-22 (slice D): row-expand detail — step list + TaskRun history ──
// Single-open accordion (same UX as /logs). The step list is parsed
// client-side from task.description (already in the /api/tasks payload via
// parseTaskSteps, the twin of the backend TaskSteps.parse); the run history
// is lazy-loaded from /api/tasks/{id}/runs on first expand and cached.
// Independent per-row expansion: expanding one task never collapses another.
// A reactive Set tracks the open ids; the run-history maps below are already
// keyed by task id, so each open row keeps its own history.
const expandedIds = reactive(new Set<number>())
const runsByTask = reactive<Record<number, TaskRunView[]>>({})
const runsLoading = reactive<Record<number, boolean>>({})
const runsError = reactive<Record<number, string | null>>({})

// JCLAW-455: per-task Slack delivery-reachability advisory, fetched lazily on
// expand (and refreshed after a delivery edit). null = reachable / not applicable.
const deliveryAdvisories = reactive<Record<number, string | null>>({})

// force=true re-probes even if already fetched (used after a delivery edit).
async function loadDeliveryAdvisory(id: number, force = false) {
  if (!force && deliveryAdvisories[id] !== undefined) return
  try {
    const r = await $fetch<{ advisory: string | null }>(`/api/tasks/${id}/delivery-advisory`)
    deliveryAdvisories[id] = r.advisory
  }
  catch {
    // Best-effort preflight — a probe failure must never block the page.
    deliveryAdvisories[id] = null
  }
}

// Per task: the 2 s silent poll and an explicit load can overlap, and only the newest answer counts.
const runsRequest: Record<number, number> = {}
async function loadRuns(id: number, silent = false) {
  const request = (runsRequest[id] ?? 0) + 1
  runsRequest[id] = request
  if (!silent) runsLoading[id] = true
  runsError[id] = null
  try {
    const runs = await $fetch<TaskRunView[]>(`/api/tasks/${id}/runs?limit=20`)
    if (runsRequest[id] !== request) return
    runsByTask[id] = runs
  }
  catch (e) {
    // A silent poll failure is transient — keep the last good history rather
    // than flashing an error over a row the user is watching.
    if (!silent && runsRequest[id] === request) runsError[id] = e instanceof Error ? e.message : 'Failed to load run history'
  }
  finally {
    if (!silent && runsRequest[id] === request) runsLoading[id] = false
  }
}

function toggleExpand(id: number) {
  if (expandedIds.has(id)) {
    expandedIds.delete(id)
    return
  }
  expandedIds.add(id)
  // Lazy-load the run history on first expand; the live SSE refresh
  // (slice L) reuses loadRuns to keep each open task's history current.
  if (runsByTask[id] === undefined && !runsLoading[id]) {
    void loadRuns(id)
  }
  // JCLAW-455: probe Slack delivery reachability on first expand.
  void loadDeliveryAdvisory(id)
}

// Steps for an expanded row, parsed from its description. Called only inside
// the expanded detail block (guarded by expandedIds.has), so the parse cost
// is bounded to the handful of open rows.
function stepsFor(task: Task): string[] {
  return parseTaskSteps(task.description)
}

// colspan for the expanded detail row: every visible column, including the
// leading checkbox column when bulk-select is active. JCLAW-420 added the
// Channel column, so the base count is 9 (10 with the checkbox column).
const tableColspan = computed(() => (selectMode.value ? 10 : 9))

// ── JCLAW-22 (slice E): inline step editor ──
// Editing is tied to the expanded row, one task at a time. editSteps is a
// working copy of the parsed steps; saving re-serialises it (single step →
// plain text, multiple → JSON array via serializeTaskSteps) and PATCHes the
// task's description, then refreshes so the read-only view reflects it.
const editingId = ref<number | null>(null)
const editSteps = ref<string[]>([])
const savingSteps = ref(false)
const stepsError = ref<string | null>(null)

function startEditSteps(task: Task) {
  const steps = parseTaskSteps(task.description)
  editSteps.value = steps.length ? [...steps] : ['']
  stepsError.value = null
  editingId.value = task.id
}

function cancelEditSteps() {
  editingId.value = null
  editSteps.value = []
  stepsError.value = null
}

function addStep() {
  editSteps.value.push('')
}

function removeStep(i: number) {
  editSteps.value.splice(i, 1)
}

function moveStep(i: number, dir: -1 | 1) {
  const arr = editSteps.value
  const j = i + dir
  if (j < 0 || j >= arr.length) return
  const a = arr[i]
  const b = arr[j]
  if (a === undefined || b === undefined) return
  arr[i] = b
  arr[j] = a
}

// One instance serves the four inline editors; each copies the message into its own ref right after its await.
const inlineEdit = useSaveAttempt()

async function saveSteps(task: Task) {
  savingSteps.value = true
  stepsError.value = null
  const description = serializeTaskSteps(editSteps.value)
  const ok = await inlineEdit.attempt(() => $fetch(`/api/tasks/${task.id}`, { method: 'PATCH', body: { description } }))
  if (ok) {
    editingId.value = null
    editSteps.value = []
    refresh()
  }
  else {
    stepsError.value = inlineEdit.saveError.value!.message
  }
  savingSteps.value = false
}

// ── JCLAW-426: inline name editor ──
// Same expanded-row model as the step editor, scoped to one task. Name is
// required (unlike description), so an empty value is blocked client-side
// before the PATCH; the backend re-validates and 400s on blank.
const editingNameId = ref<number | null>(null)
const editName = ref('')
const savingName = ref(false)
const nameError = ref<string | null>(null)

function startEditName(task: Task) {
  editName.value = task.name
  nameError.value = null
  editingNameId.value = task.id
}

function cancelEditName() {
  editingNameId.value = null
  editName.value = ''
  nameError.value = null
}

async function saveName(task: Task) {
  const name = editName.value.trim()
  if (!name) {
    nameError.value = 'Name cannot be empty'
    return
  }
  savingName.value = true
  nameError.value = null
  const ok = await inlineEdit.attempt(() => $fetch(`/api/tasks/${task.id}`, { method: 'PATCH', body: { name } }))
  if (ok) {
    editingNameId.value = null
    editName.value = ''
    refresh()
  }
  else {
    nameError.value = inlineEdit.saveError.value!.message
  }
  savingName.value = false
}

// ── JCLAW-420: inline delivery (output channel) editor ──
// Same shape as the step editor above, scoped to the expanded row. The text
// input takes a raw grammar string (`tool:send_gmail_message`, `telegram:123`,
// `none`, …); the backend re-validates it (JCLAW-417) and returns 400 with a
// message on a bad value, which we surface verbatim. On success we refresh so
// the read-only deliveryLabel reflects the new value.
const editingDeliveryId = ref<number | null>(null)
const editDelivery = ref('')
const savingDelivery = ref(false)
const deliveryError = ref<string | null>(null)

function startEditDelivery(task: Task) {
  editDelivery.value = typeof task.delivery === 'string' ? task.delivery : ''
  deliveryError.value = null
  editingDeliveryId.value = task.id
}

function cancelEditDelivery() {
  editingDeliveryId.value = null
  editDelivery.value = ''
  deliveryError.value = null
}

async function saveDelivery(task: Task) {
  savingDelivery.value = true
  deliveryError.value = null
  const delivery = editDelivery.value.trim()
  const ok = await inlineEdit.attempt(() => $fetch(`/api/tasks/${task.id}`, { method: 'PATCH', body: { delivery } }))
  if (ok) {
    editingDeliveryId.value = null
    editDelivery.value = ''
    refresh()
    // JCLAW-455: the target changed — re-probe so the advisory reflects the new channel.
    void loadDeliveryAdvisory(task.id, true)
  }
  else {
    // A 400's body carries the validation reason. No fallback: it would outrank the transport's
    // message, hiding whether the server refused or was never reached.
    deliveryError.value = inlineEdit.saveError.value!.message
  }
  savingDelivery.value = false
}

// JCLAW-1106: per-task timezone override. Offered only for CRON and SCHEDULED —
// INTERVAL and IMMEDIATE are duration-based and ignore the field, so a control
// there would imply an effect that does not exist. An empty selection clears the
// override and returns the task to the resolver's default chain.
const editingTimezoneId = ref<number | null>(null)
const editTimezone = ref('')
const savingTimezone = ref(false)
const timezoneError = ref<string | null>(null)
const timezoneOptions = ref<string[]>([])
const timezoneDefault = ref<string | null>(null)

// ~600 zone ids, so fetch on first edit rather than on page load. /api/timezones
// also returns the effective task-scheduling default, which names what "inherit"
// actually resolves to instead of leaving the operator to guess.
async function loadTimezoneOptions() {
  if (timezoneOptions.value.length) return
  try {
    const r = await $fetch<{ timezones: string[], default: string }>('/api/timezones')
    timezoneOptions.value = r?.timezones ?? []
    timezoneDefault.value = r?.default ?? null
  }
  catch { /* non-fatal: the select still offers inherit + the stored value */ }
}

function startEditTimezone(task: Task) {
  editTimezone.value = task.timezone ?? ''
  timezoneError.value = null
  editingTimezoneId.value = task.id
  void loadTimezoneOptions()
}

function cancelEditTimezone() {
  editingTimezoneId.value = null
  editTimezone.value = ''
  timezoneError.value = null
}

async function saveTimezone(task: Task) {
  savingTimezone.value = true
  timezoneError.value = null
  // null, not '': the backend reads an explicit null as "clear the override".
  const timezone = editTimezone.value === '' ? null : editTimezone.value
  const ok = await inlineEdit.attempt(() => $fetch(`/api/tasks/${task.id}`, { method: 'PATCH', body: { timezone } }))
  if (ok) {
    editingTimezoneId.value = null
    refresh()
  }
  else {
    // No fallback: it would outrank the transport's message, hiding whether the server refused or was never reached.
    timezoneError.value = inlineEdit.saveError.value!.message
  }
  savingTimezone.value = false
}

// The zone in force, and where it came from — a task showing only "Asia/Tokyo"
// gives no way to tell an override from the inherited default.
function timezoneLabel(task: Task): string {
  const effective = task.effectiveTimezone ?? '—'
  return task.timezone ? effective : `${effective} (inherited)`
}

// ── JCLAW-22 (slice P): TaskRun trace in a PeekPanel ──
// The shared PeekPanel lazy-loads a run's task_run_message rows (turn-by-turn
// trace) from /api/task-runs/{id}/messages. Opened either from a run row in
// the history (openTrace) or from a transcript-search hit (openTraceForHit,
// slice T) — both funnel through loadTrace with their own title/subtitle.
const peekOpen = ref(false)
const peekTitle = ref('Run trace')
const peekSubtitle = ref('')
const peekMessages = ref<TaskRunMessageView[]>([])
// The coding runs this task run started; each shows its own log above the trace.
const peekCodingRuns = ref<SubagentRunView[]>([])
const peekLoading = ref(false)
const peekError = ref<string | null>(null)
// The run open in the trace panel, plus its owning task (when opened from a
// history row) — the live poll uses these to keep the run's status fresh and
// stream its trace while it's still RUNNING.
const peekRunId = ref<number | null>(null)
const peekTaskId = ref<number | null>(null)

// Opening another run while a trace or its silent refresh is in flight: only the newest answer counts.
const traceLoads = useLatestRequest()
// Named, not inline Promise<[…[]]>: CodeQL blanks `]]>` in Vue scripts as an XHTML CDATA end, breaking its parse.
type TraceParts = [TaskRunMessageView[], SubagentRunView[]]
function fetchTrace(runId: number): Promise<TraceParts> {
  return Promise.all([
    $fetch<TaskRunMessageView[]>(`/api/task-runs/${runId}/messages`),
    $fetch<SubagentRunView[]>(`/api/subagent-runs?coding=true&parentTaskRunId=${runId}&limit=100`),
  ])
}
async function loadTrace(runId: number, title: string, subtitle: string, taskId: number | null = null) {
  const request = traceLoads.begin()
  peekRunId.value = runId
  peekTaskId.value = taskId
  peekTitle.value = title
  peekSubtitle.value = subtitle
  peekOpen.value = true
  peekMessages.value = []
  peekCodingRuns.value = []
  peekError.value = null
  peekLoading.value = true
  try {
    const [messages, codingRuns] = await fetchTrace(runId)
    if (!traceLoads.isCurrent(request)) return
    peekMessages.value = messages
    peekCodingRuns.value = codingRuns
  }
  catch (e) {
    if (traceLoads.isCurrent(request)) peekError.value = e instanceof Error ? e.message : 'Failed to load trace'
  }
  finally {
    if (traceLoads.isCurrent(request)) peekLoading.value = false
  }
}

// Silent re-fetch of the open trace (no spinner, no clear) — the live poll uses
// it so new turns of a RUNNING run append in place as the fire proceeds.
async function refreshOpenTrace() {
  if (peekRunId.value == null) return
  const request = traceLoads.begin()
  try {
    const [messages, codingRuns] = await fetchTrace(peekRunId.value)
    if (!traceLoads.isCurrent(request)) return
    peekMessages.value = messages
    peekCodingRuns.value = codingRuns
  }
  catch { /* transient — the next tick retries */ }
}

// Whether the open run is still in flight, derived from the loaded run lists so
// it self-corrects the instant a refresh flips the run terminal.
const peekRunIsRunning = computed(() => {
  if (peekRunId.value == null) return false
  for (const runs of Object.values(runsByTask)) {
    const hit = runs.find(r => r.id === peekRunId.value)
    if (hit) return hit.status === 'RUNNING'
  }
  return false
})

function openTrace(run: TaskRunView, taskId?: number) {
  const when = run.startedAt ? new Date(run.startedAt).toLocaleString() : ''
  void loadTrace(run.id, `Run trace — ${run.status ?? ''}`, when, taskId ?? null)
}

function closeTrace() {
  peekOpen.value = false
  peekRunId.value = null
  peekTaskId.value = null
}

// When the open run finishes (RUNNING → terminal) pull the final trace once, so
// the last turns written between polls aren't missed.
watch(peekRunIsRunning, (running, wasRunning) => {
  if (wasRunning && !running && peekOpen.value) void refreshOpenTrace()
})

// ── JCLAW-22 (slice T): transcript search ──
// Distinct from the FilterBar's q (task name/description, JCLAW-304): this
// searches task_run_message bodies via the shipped /api/task-runs/search
// (every word, each matched by its beginning). Each hit opens the run's trace
// in the same PeekPanel.
const transcriptQuery = ref('')
const transcriptHits = ref<TranscriptSearchHit[]>([])
const transcriptSearching = ref(false)
const transcriptError = ref<ApiErrorDetails | null>(null)
const transcriptSearches = useLatestRequest()
const transcriptActive = ref(false)

async function searchTranscripts() {
  const q = transcriptQuery.value.trim()
  if (!q) {
    clearTranscriptSearch()
    return
  }
  transcriptActive.value = true
  transcriptSearching.value = true
  const request = transcriptSearches.begin()
  try {
    const hits = await $fetch<TranscriptSearchHit[]>(
      `/api/task-runs/search?q=${encodeURIComponent(q)}&limit=50`,
    )
    if (!transcriptSearches.isCurrent(request)) return
    transcriptHits.value = hits
    transcriptError.value = null
  }
  catch (e) {
    if (!transcriptSearches.isCurrent(request)) return
    transcriptError.value = apiErrorDetails(e)
    transcriptHits.value = []
  }
  finally {
    if (transcriptSearches.isCurrent(request)) transcriptSearching.value = false
  }
}

function clearTranscriptSearch() {
  transcriptSearches.begin()
  transcriptSearching.value = false
  transcriptQuery.value = ''
  transcriptHits.value = []
  transcriptActive.value = false
  transcriptError.value = null
}

// `q:` and `transcript:` search two parts of the index, and either or both can be on screen.
const filterBar = ref<{ focusQuery: () => void } | null>(null)
const { searchNote, searchDescribedBy, focusSearch } = useSearchIndexNote(filterBar)
const searchOnScreen = computed(() => [qFilter.value, transcriptQuery.value].filter(Boolean).join(' '))
const searchLoading = computed(() => (!!qFilter.value && tasksStatus.value === 'pending') || transcriptSearching.value)
const searchFailed = computed(() => (!!qFilter.value && !!tasksError.value) || !!transcriptError.value)
function searchAgain() {
  if (qFilter.value) void refresh()
  if (transcriptQuery.value) void searchTranscripts()
}

function openTraceForHit(hit: TranscriptSearchHit) {
  if (hit.taskRunId == null) return
  const when = hit.createdAt ? new Date(hit.createdAt).toLocaleString() : ''
  void loadTrace(hit.taskRunId, `Trace — ${hit.taskName ?? 'run'}`, `${hit.role ?? ''} · ${when}`)
}

function openTraceForRun(run: RecentRunView) {
  const when = run.startedAt ? new Date(run.startedAt).toLocaleString() : ''
  void loadTrace(run.id, `Trace — ${run.taskName ?? 'run'}`, `${run.status ?? ''} · ${when}`)
}

// ── JCLAW-22 (slice X): CSV/JSON audit export ──
// The FilterBar's Export button downloads a JSON audit bundle of the current
// (filtered) tasks, each with its TaskRuns. The trace PeekPanel adds a
// per-run export of that run's task_run_message rows (the "selected" rows).
const exporting = ref(false)

function fileStamp(): string {
  return new Date().toISOString().replaceAll(':', '-').slice(0, 19)
}

function downloadBlob(filename: string, content: string, type: string) {
  const blob = new Blob([content], { type })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}

async function exportTasksBundle() {
  if (exporting.value) return
  const list = tasks.value ?? []
  if (!list.length) return
  exporting.value = true
  try {
    const tasksWithRuns = await Promise.all(list.map(async (t) => {
      const runs = await $fetch<TaskRunView[]>(`/api/tasks/${t.id}/runs?limit=200`).catch(() => [])
      return { ...t, runs }
    }))
    const payload = {
      exportedAt: new Date().toISOString(),
      taskCount: tasksWithRuns.length,
      tasks: tasksWithRuns,
    }
    downloadBlob(`jclaw-tasks-audit-${fileStamp()}.json`, JSON.stringify(payload, null, 2), 'application/json')
  }
  finally {
    exporting.value = false
  }
}

function exportTrace() {
  if (!peekMessages.value.length) return
  const payload = {
    title: peekTitle.value,
    exportedAt: new Date().toISOString(),
    messages: peekMessages.value,
  }
  downloadBlob(`jclaw-run-trace-${fileStamp()}.json`, JSON.stringify(payload, null, 2), 'application/json')
}

// ── JCLAW-22 (slice L): live updates via SSE + elapsed-time indicator ──
const { onEvent } = useEventBus()

// 1s tick drives the live elapsed-time indicator for RUNNING runs.
const nowMs = ref(Date.now())
let tickHandle: ReturnType<typeof setInterval> | undefined
let liveTraceHandle: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  tickHandle = setInterval(() => {
    nowMs.value = Date.now()
  }, 1000)
  // Live trace poll: the SSE bus emits only lifecycle events (started /
  // completed / …), not the per-turn growth of an in-flight run. So while a
  // RUNNING run is on screen — expanded in the history, or open in the trace
  // panel — re-fetch it every 2s (silently) so its partial clip and trace fill
  // in as the fire proceeds.
  liveTraceHandle = setInterval(() => {
    void liveTracePoll()
  }, 2000)
})
onUnmounted(() => {
  if (tickHandle) clearInterval(tickHandle)
  if (liveTraceHandle) clearInterval(liveTraceHandle)
})

async function liveTracePoll() {
  const taskIds = new Set<number>(expandedIds)
  if (peekOpen.value && peekTaskId.value != null) taskIds.add(peekTaskId.value)
  for (const id of taskIds) {
    if (runsByTask[id]?.some(r => r.status === 'RUNNING')) void loadRuns(id, true)
  }
  if (peekOpen.value && peekRunIsRunning.value) void refreshOpenTrace()
}

function elapsedSince(startedAt: string | null): string {
  if (!startedAt) return ''
  const secs = Math.max(0, Math.floor((nowMs.value - new Date(startedAt).getTime()) / 1000))
  const m = Math.floor(secs / 60)
  const s = secs % 60
  return m > 0 ? `${m}m ${s}s` : `${s}s`
}

// Real-time list updates: any task lifecycle event (published on the SSE bus
// by TaskLifecycleEvents) refreshes the list and the open task's run history.
// Debounced so a burst of events collapses to one refetch; skipped mid-edit
// so an in-progress step edit isn't disrupted.
let liveRefreshHandle: ReturnType<typeof setTimeout> | undefined
function scheduleLiveRefresh() {
  if (liveRefreshHandle) clearTimeout(liveRefreshHandle)
  liveRefreshHandle = setTimeout(() => {
    if (editingId.value != null || editingDeliveryId.value != null || editingNameId.value != null
      || editingTimezoneId.value != null) return
    refreshAll()
    for (const id of expandedIds) void loadRuns(id)
  }, 400)
}

for (const evt of ['task.started', 'task.completed', 'task.failed', 'task.delivered', 'task.delivery_failed', 'task.lost']) {
  onEvent(evt, scheduleLiveRefresh)
}
onUnmounted(() => {
  if (liveRefreshHandle) clearTimeout(liveRefreshHandle)
})

// LOST sits between RUNNING (blue) and FAILED (red) on the heat axis —
// the task is stuck but db-scheduler will auto-recover it. Orange
// communicates "needs attention but not yet a terminal failure".
const statusColors: Record<string, string> = {
  PENDING: 'text-yellow-700 dark:text-yellow-400',
  ACTIVE: 'text-emerald-700 dark:text-emerald-400',
  PAUSED: 'text-amber-700 dark:text-amber-400',
  RUNNING: 'text-blue-700 dark:text-blue-400',
  LOST: 'text-orange-700 dark:text-orange-400',
  COMPLETED: 'text-green-700 dark:text-green-400',
  FAILED: 'text-red-700 dark:text-red-400',
  CANCELLED: 'text-fg-muted',
}

// v0.12.38: ACTIVE was promoted from a frontend display-only alias to a
// real Task.Status enum value. Recurring tasks now arrive with status =
// "ACTIVE" directly from the API, so we no longer need a per-row mapping
// helper. statusColors[task.status] resolves correctly for both PENDING
// (one-shot waiting) and ACTIVE (recurring ongoing).

/** PAUSED is display-only: pause sets a flag and leaves the row ACTIVE/PENDING,
 *  so without this the pill reads ACTIVE on a schedule that will not fire. */
function displayStatus(t: Task): string {
  return t.paused && isLive(t) ? 'PAUSED' : t.status
}

/**
 * JCLAW-420: humanize a task's `delivery` (output channel) for display,
 * mirroring the JCLAW-417 backend grammar 3 states:
 *   - `tool:<name>`               → the tool name (agent self-delivers inline)
 *   - null / blank / `none`       → "none" (no delivery)
 *   - `<channel>:<target>` / bare → the channel name (telegram/slack/whatsapp/web;
 *                                    `email:` kept as a legacy-row alias)
 * The `delivery` field rides the Task index signature (not a declared
 * property), so it's narrowed to a string before parsing.
 */
function deliveryLabel(task: Task): string {
  const raw = typeof task.delivery === 'string' ? task.delivery.trim() : ''
  if (!raw || raw.toLowerCase() === 'none') return 'none'
  if (raw.startsWith('tool:')) return raw.slice('tool:'.length)
  const colon = raw.indexOf(':')
  const channel = colon === -1 ? raw : raw.slice(0, colon)
  return channel
}

// JCLAW-438: humanSchedule / humanCron / humanDuration / formatTime12h moved
// to utils/schedule.ts (auto-imported) so the Reminders page shares the same
// cron/interval humanizers instead of duplicating ~50 lines.

/**
 * JCLAW-261: which IANA zone should the Next Run column render this
 * task's timestamp in? CRON / SCHEDULED carry a meaningful per-task
 * (or default-resolved) zone; INTERVAL and IMMEDIATE are duration-
 * based and have no wall-clock binding — render those in the browser's
 * local zone (return undefined to fall through formatDateTime's
 * default behavior). The datetime formatter itself (formatDateTime) is
 * shared from utils/schedule.ts.
 */
function zoneForTaskRender(task: Task): string | undefined {
  if (task.type !== 'CRON' && task.type !== 'SCHEDULED') return undefined
  return task.effectiveTimezone ?? undefined
}

// (JCLAW-304: status/type select ids were retired with their dropdowns.
// FilterBar manages its own ARIA labels on the underlying input.)
</script>

<template>
  <div>
    <!-- Three zones: title (left), retention TTL (dead-centered via the auto
         middle column flanked by equal 1fr sides), action icons (right). The
         1fr/auto/1fr grid centers the label on the row regardless of the left
         and right group widths. -->
    <div class="grid grid-cols-[1fr_auto_1fr] items-center mb-6">
      <div class="flex items-center gap-3">
        <h1 class="text-lg font-semibold text-fg-strong">
          Tasks
        </h1>
        <!-- View switcher (icon-only, tooltips): table / calendar. Sits next
             to the title. State persists in the URL (?view=calendar) so
             refresh and shareable links survive. -->
        <div
          v-if="!selectMode"
          class="inline-flex border border-input divide-x divide-input"
          role="tablist"
          aria-label="Task view"
        >
          <button
            v-for="opt in ([
              { id: 'table', label: 'Table', icon: TableCellsIcon },
              { id: 'calendar', label: 'Calendar', icon: CalendarDaysIcon },
            ] as const)"
            :key="opt.id"
            type="button"
            role="tab"
            :aria-selected="view === opt.id"
            :title="`${opt.label} view`"
            :aria-label="`${opt.label} view`"
            class="p-2 inline-flex items-center transition-colors"
            :class="view === opt.id
              ? 'bg-muted text-fg-strong'
              : 'text-fg-muted hover:text-fg-strong'"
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
      <!-- JCLAW-259: live retention TTL, centered on the row. Subtle muted text
           so it doesn't compete with the page title but stays visible enough
           that operators don't get surprised by auto-deletes. Sourced from
           tasks.retentionDays (default 30, 0 = disabled). Wrapper is always
           present so it holds the center grid column even when the link is
           hidden (retentionDays null). -->
      <div class="flex justify-center">
        <NuxtLink
          v-if="retentionDisplay"
          to="/settings?section=tasks"
          class="inline-flex items-center leading-none text-xs text-fg-muted hover:text-fg-strong transition-colors"
          title="Configure in Settings → Tasks"
        >
          {{ retentionDisplay }}
        </NuxtLink>
      </div>
      <div class="flex items-center gap-2 justify-self-end">
        <template v-if="!selectMode">
          <button
            :disabled="!tasks?.length"
            class="p-2 border border-input text-fg-muted hover:text-fg-strong hover:border-neutral-500 disabled:opacity-40 disabled:hover:text-fg-muted disabled:hover:border-input transition-colors"
            title="Reset stats — delete completed/failed/cancelled run history and reset the run KPIs"
            aria-label="Reset stats"
            @click="resetStats"
          >
            <ArrowPathIcon
              class="w-4 h-4"
              aria-hidden="true"
            />
          </button>
          <button
            :disabled="!tasks?.length"
            class="p-2 border border-input text-fg-muted hover:text-red-700 dark:hover:text-red-400 hover:border-red-700/50 disabled:opacity-40 disabled:hover:text-fg-muted disabled:hover:border-input transition-colors"
            title="Delete tasks"
            @click="enterSelectMode"
          >
            <TrashIcon
              class="w-4 h-4"
              aria-hidden="true"
            />
          </button>
        </template>
        <template v-else>
          <button
            class="px-3 py-1.5 border border-input text-fg-muted text-xs hover:text-fg-strong hover:border-neutral-500 transition-colors"
            @click="exitSelectMode"
          >
            Cancel
          </button>
          <button
            :disabled="!selectedIds.size || deletingBulk"
            class="px-3 py-1.5 bg-red-700 text-white text-xs font-medium hover:bg-red-600 disabled:opacity-40 transition-colors"
            @click="deleteSelected"
          >
            Delete {{ selectedIds.size || '' }}
          </button>
        </template>
      </div>
    </div>
    <ApiErrorAlert
      :error="listError"
      headline="Could not load tasks"
      :retry="refreshAll"
      :retrying="tasksStatus === 'pending'"
      class="mb-4"
      @recovered="focusSearch"
    />
    <ApiErrorAlert
      :error="bulkError"
      class="mb-4"
    />
    <ApiErrorAlert
      :error="rowActionError"
      class="mb-4"
    />

    <!-- JCLAW-22 (slice K): dashboard KPI strip. Refetched live on task
         lifecycle events so the counts stay current. -->
    <div
      v-if="stats"
      class="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-4 xl:grid-cols-8 gap-2 mb-4"
    >
      <div class="bg-surface-elevated border border-border px-3 py-2">
        <div class="text-xs uppercase tracking-wider text-fg-muted">
          Runs today
        </div>
        <div class="text-lg font-semibold text-fg-strong">
          {{ stats.runsToday }}
        </div>
      </div>
      <div class="bg-surface-elevated border border-border px-3 py-2">
        <div class="text-xs uppercase tracking-wider text-fg-muted">
          Success rate
        </div>
        <div class="text-lg font-semibold text-fg-strong">
          {{ stats.successRate != null ? `${Math.round(stats.successRate * 100)}%` : '—' }}
        </div>
      </div>
      <div class="bg-surface-elevated border border-border px-3 py-2">
        <div class="text-xs uppercase tracking-wider text-fg-muted">
          Avg duration
        </div>
        <div class="text-lg font-semibold text-fg-strong">
          {{ stats.avgDurationMs != null ? `${(stats.avgDurationMs / 1000).toFixed(1)}s` : '—' }}
        </div>
      </div>
      <div class="bg-surface-elevated border border-border px-3 py-2">
        <div class="text-xs uppercase tracking-wider text-fg-muted">
          Running
        </div>
        <div
          class="text-lg font-semibold"
          :class="stats.runningCount > 0 ? 'text-blue-700 dark:text-blue-400' : 'text-fg-strong'"
        >
          {{ stats.runningCount }}
        </div>
      </div>
      <div class="bg-surface-elevated border border-border px-3 py-2">
        <div class="text-xs uppercase tracking-wider text-fg-muted">
          Paused
        </div>
        <div
          class="text-lg font-semibold"
          :class="stats.pausedCount > 0 ? 'text-amber-700 dark:text-amber-400' : 'text-fg-strong'"
        >
          {{ stats.pausedCount }}
        </div>
      </div>
      <div class="bg-surface-elevated border border-border px-3 py-2">
        <div class="text-xs uppercase tracking-wider text-fg-muted">
          Active
        </div>
        <div
          class="text-lg font-semibold"
          :class="stats.activeCount > 0 ? 'text-emerald-700 dark:text-emerald-400' : 'text-fg-strong'"
        >
          {{ stats.activeCount }}
        </div>
      </div>
      <div class="bg-surface-elevated border border-border px-3 py-2">
        <div class="text-xs uppercase tracking-wider text-fg-muted">
          Pending
        </div>
        <div
          class="text-lg font-semibold"
          :class="stats.pendingCount > 0 ? 'text-yellow-700 dark:text-yellow-400' : 'text-fg-strong'"
        >
          {{ stats.pendingCount }}
        </div>
      </div>
      <div class="bg-surface-elevated border border-border px-3 py-2">
        <div class="text-xs uppercase tracking-wider text-fg-muted">
          Failed
        </div>
        <div
          class="text-lg font-semibold"
          :class="stats.failedCount > 0 ? 'text-red-700 dark:text-red-400' : 'text-fg-strong'"
        >
          {{ stats.failedCount }}
        </div>
      </div>
    </div>

    <!-- One filter bar drives everything. JCLAW-304 replaced the legacy
         status/type selects with this FilterBar; the `q:KEYWORD` token runs
         FTS over the TASK Lucene scope (task.name + task.description virtual
         doc); `status:`, `type:`, and `agent:` are equality keys the backend
         intersects with the FTS hit set. The `transcript:` token is a separate
         scope (task_run_message bodies) — see onFiltersChanged; its results
         render in the hit panel below, not the table. Multi-word transcript
         queries are quoted so they survive tokenization: transcript:"send the
         invoice" (every word required, each by its beginning). -->
    <div class="mb-4">
      <FilterBar
        ref="filterBar"
        storage-key="tasks"
        placeholder="Filter... (e.g., q:invoice type:CRON status:PENDING transcript:&quot;daily briefing&quot;)"
        :filter-keys="['q', 'status', 'type', 'agent', 'transcript']"
        :described-by="searchDescribedBy"
        @update:filters="onFiltersChanged"
        @export="exportTasksBundle"
      />
      <SearchIndexNote
        ref="searchNote"
        class="mt-2"
        :scopes="['TASK', 'TASK_RUN_MESSAGE']"
        :query="searchOnScreen"
        :loading="searchLoading"
        :failed="searchFailed"
        @ended="searchAgain"
      />
    </div>

    <!-- JCLAW-22 (slice T): transcript search over task_run_message bodies,
         driven by the FilterBar's `transcript:` token (distinct scope from
         `q:`). Each hit opens the run's turn-by-turn trace in the PeekPanel. -->
    <div
      v-if="transcriptActive"
      class="bg-surface-elevated border border-border mb-4"
    >
      <div class="px-4 py-2 text-xs uppercase tracking-wider font-medium text-fg-muted border-b border-border bg-muted/30">
        Transcript results for "{{ transcriptQuery }}"
      </div>
      <p
        v-if="transcriptSearching && !transcriptError"
        class="px-4 py-6 text-center text-sm text-fg-muted"
      >
        Searching…
      </p>
      <ApiErrorAlert
        v-else-if="transcriptError"
        :error="transcriptError"
        headline="Could not search the transcripts"
        :retry="searchTranscripts"
        :retrying="transcriptSearching"
        class="px-4 py-3"
        @recovered="focusSearch"
      />
      <p
        v-else-if="!transcriptHits.length"
        class="px-4 py-6 text-center text-sm text-fg-muted"
      >
        No transcript matches.
      </p>
      <ul
        v-else
        class="divide-y divide-border"
      >
        <li
          v-for="hit in transcriptHits"
          :key="hit.messageId"
        >
          <button
            type="button"
            class="w-full text-left px-4 py-2.5 hover:bg-muted transition-colors bg-transparent cursor-pointer"
            @click="openTraceForHit(hit)"
          >
            <div class="flex flex-wrap items-center gap-2 mb-0.5">
              <span class="text-xs text-fg-primary font-medium">{{ hit.taskName ?? '—' }}</span>
              <span class="text-xs font-mono uppercase text-fg-muted">{{ hit.role }}</span>
              <span
                v-if="hit.agentName"
                class="text-xs text-fg-muted"
              >· {{ hit.agentName }}</span>
              <span
                v-if="hit.createdAt"
                class="text-xs text-fg-muted ml-auto"
              >{{ new Date(hit.createdAt).toLocaleString() }}</span>
            </div>
            <p class="text-xs text-fg-muted break-words">
              {{ hit.snippet }}
            </p>
          </button>
        </li>
      </ul>
    </div>

    <!-- Empty state — onboarding copy when there are genuinely no tasks; a
         plain "no matches" when a filter is narrowing an otherwise non-empty
         set so the chat hint doesn't mislead. A failed read empties the list, so
         neither this nor the table or calendar below speaks for it. -->
    <section
      v-if="view === 'table' && !tasksError && !tasks?.length"
      class="border border-dashed border-border bg-surface-elevated px-6 py-12 text-center"
    >
      <template v-if="hasActiveFilters">
        <ClipboardDocumentCheckIcon class="mx-auto h-10 w-10 text-fg-muted" />
        <h2 class="mt-3 text-sm font-medium text-fg-strong">
          No tasks match your filters
        </h2>
        <p class="mt-1 text-sm text-fg-muted">
          Clear the filter bar to see all tasks.
        </p>
      </template>
      <template v-else>
        <ClipboardDocumentCheckIcon class="mx-auto h-10 w-10 text-fg-muted" />
        <h2 class="mt-3 text-sm font-medium text-fg-strong">
          No tasks yet
        </h2>
        <p class="mt-1 text-sm text-fg-muted">
          Open
          <NuxtLink
            to="/chat"
            class="font-medium text-emerald-700 dark:text-emerald-400 underline underline-offset-2 hover:decoration-2"
          >
            a chat
          </NuxtLink>
          and say something like <em>"every weekday at 8am, summarise my unread email"</em>
          or <em>"on the 1st of each month, run the expense report"</em>.
        </p>
      </template>
    </section>

    <div
      v-else-if="view === 'table' && !tasksError"
      class="bg-surface-elevated border border-border overflow-x-auto"
    >
      <!-- table-fixed + per-column header widths: with auto layout the
           expanded detail row (a wide colspan cell) re-balanced every column
           on expand/collapse. Fixed layout sizes columns from the header row
           alone, so the detail content can't shift them. Widths sum to 100%
           (the select-mode checkbox th keeps its own w-8). -->
      <table class="w-full min-w-[72rem] text-sm table-fixed">
        <thead>
          <tr class="border-b border-border text-left text-xs text-fg-muted">
            <th
              v-if="selectMode"
              class="px-4 py-2.5 font-medium w-8"
            >
              <input
                type="checkbox"
                :checked="!!selectableRows.length && selectedIds.size === selectableRows.length"
                :indeterminate.prop="selectedIds.size > 0 && selectedIds.size < selectableRows.length"
                aria-label="Select all tasks on this page"
                @change="toggleSelectAll"
              >
            </th>
            <th class="px-4 py-2.5 font-medium w-[18%]">
              Name
            </th>
            <th class="px-4 py-2.5 font-medium w-[6%]">
              Type
            </th>
            <th class="px-4 py-2.5 font-medium w-[19.5%]">
              Schedule
            </th>
            <th class="px-4 py-2.5 font-medium w-[7%]">
              Status
            </th>
            <th class="px-4 py-2.5 font-medium w-[6%]">
              Agent
            </th>
            <th class="px-4 py-2.5 font-medium w-[8%]">
              Channel
            </th>
            <th class="px-4 py-2.5 font-medium w-[19.5%]">
              Next Run
            </th>
            <th class="px-4 py-2.5 font-medium w-[6%]">
              Retries
            </th>
            <th class="px-4 py-2.5 font-medium text-right w-[10%]">
              Actions
            </th>
          </tr>
        </thead>
        <tbody class="divide-y divide-border">
          <template
            v-for="task in tasks"
            :key="task.id"
          >
            <!-- The row click is a mouse shortcut for the row's checkbox, which is the keyboard path. -->
            <tr
              :class="{ 'bg-muted/30 cursor-pointer': selectMode }"
              @click="selectMode ? toggleSelection(task.id) : undefined"
            >
              <td
                v-if="selectMode"
                class="px-4 py-2.5 w-8"
              >
                <input
                  type="checkbox"
                  :checked="selectedIds.has(task.id)"
                  :aria-label="`Select ${task.name}`"
                  @click.stop="toggleSelection(task.id)"
                >
              </td>
              <td class="px-4 py-2.5 text-fg-primary">
                <button
                  type="button"
                  class="inline-flex items-center gap-1.5 text-left bg-transparent border-0 cursor-pointer text-fg-primary hover:text-fg-strong transition-colors"
                  :aria-expanded="expandedIds.has(task.id)"
                  :aria-label="`Toggle details for ${task.name}`"
                  @click.stop="toggleExpand(task.id)"
                >
                  <ChevronRightIcon
                    :class="expandedIds.has(task.id) ? 'rotate-90' : ''"
                    class="h-3.5 w-3.5 text-fg-muted shrink-0 transition-transform"
                    aria-hidden="true"
                  />
                  {{ task.name }}
                </button>
                <p
                  v-if="displayStatus(task) === 'PAUSED' && task.pauseReason"
                  data-testid="pause-reason"
                  class="mt-0.5 text-xs text-amber-700 dark:text-amber-400 break-words line-clamp-3"
                  :title="task.pauseReason"
                >
                  {{ task.pauseReason }}
                </p>
              </td>
              <td class="px-4 py-2.5 text-fg-muted font-mono text-xs">
                {{ task.type }}
              </td>
              <td class="px-4 py-2.5 text-fg-muted text-xs">
                {{ humanSchedule(task) }}
              </td>
              <td class="px-4 py-2.5">
                <span
                  :class="statusColors[displayStatus(task)]"
                  class="text-xs font-mono"
                >{{ displayStatus(task) }}</span>
              </td>
              <td class="px-4 py-2.5 text-fg-muted">
                {{ task.agentName || '—' }}
              </td>
              <td class="px-4 py-2.5 text-fg-muted font-mono text-xs">
                {{ deliveryLabel(task) }}
              </td>
              <td class="px-4 py-2.5 text-fg-muted text-xs">
                {{ task.nextRunAt ? formatDateTime(task.nextRunAt, zoneForTaskRender(task)) : '—' }}
              </td>
              <td class="px-4 py-2.5 text-fg-muted text-xs">
                {{ task.retryCount }}/{{ task.maxRetries }}
              </td>
              <td class="px-4 py-2.5 text-right">
                <div class="inline-flex items-center gap-1">
                  <!-- Recurring + live + idle → Run once (fires immediately; cadence kept).
                       Disabled, not hidden, while paused: TaskExecutionHandler skips a
                       paused task's fire body, so the POST would 200 and do nothing. -->
                  <button
                    v-if="!selectMode && isRecurring(task) && isLive(task) && !task.runningRunId"
                    type="button"
                    :disabled="task.paused"
                    class="p-1 transition-colors"
                    :class="task.paused
                      ? 'text-fg-muted opacity-40 cursor-not-allowed'
                      : 'text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400'"
                    :title="task.paused
                      ? `“${task.name}” is paused — resume it to run`
                      : `Run “${task.name}” once now — fires immediately, next scheduled run unchanged`"
                    :aria-label="`Run ${task.name} now`"
                    @click.stop="runNowTask(task.id)"
                  >
                    <PlayIcon
                      class="w-4 h-4"
                      aria-hidden="true"
                    />
                  </button>
                  <!-- Recurring + a run in flight → Cancel this run (JCLAW-414).
                       Gated on runningRunId, NOT isLive: a recurring task mid-fire
                       is in the RUNNING state (which isLive excludes, since pause
                       only applies to PENDING/ACTIVE), yet that is exactly when a
                       run exists to cancel. cancelRun's backend precondition is
                       run.status == RUNNING, which runningRunId already implies. -->
                  <button
                    v-else-if="!selectMode && isRecurring(task) && task.runningRunId"
                    type="button"
                    class="p-1 text-red-700 dark:text-red-400 hover:text-red-700 dark:hover:text-red-300 transition-colors"
                    :title="`Cancel the running fire of “${task.name}” — stops at the next safe point; schedule unchanged`"
                    :aria-label="`Cancel the running fire of ${task.name}`"
                    @click.stop="task.runningRunId && cancelRunningRun(task.runningRunId)"
                  >
                    <StopIcon
                      class="w-4 h-4"
                      aria-hidden="true"
                    />
                  </button>
                  <!-- Live (recurring or one-shot) → Pause toggle. One icon that
                       latches amber: swapping the glyph to Play read as "that ran",
                       not "this is off". A paused one-shot whose time passes has its
                       scheduler row dropped; resume re-arms it server-side. -->
                  <button
                    v-if="!selectMode && isLive(task)"
                    type="button"
                    :aria-pressed="task.paused"
                    class="p-1 transition-colors"
                    :class="task.paused
                      ? 'text-amber-700 dark:text-amber-400 hover:text-amber-800 dark:hover:text-amber-300'
                      : 'text-fg-muted hover:text-fg-strong'"
                    :title="task.paused
                      ? `Paused — resume schedule for “${task.name}”`
                      : `Pause schedule for “${task.name}”`"
                    :aria-label="`Pause schedule for ${task.name}`"
                    @click.stop="task.paused ? resumeTask(task.id) : pauseTask(task.id)"
                  >
                    <PauseIcon
                      class="w-4 h-4"
                      aria-hidden="true"
                    />
                  </button>
                  <!-- One-off waiting → Cancel (won't fire). Standalone v-if, not a
                       v-else-if off the toggle above: the toggle now matches one-shots
                       too, and would otherwise swallow this branch entirely. -->
                  <button
                    v-if="!selectMode && !isRecurring(task) && task.status === 'PENDING'"
                    type="button"
                    class="p-1 text-fg-muted hover:text-red-700 dark:hover:text-red-400 transition-colors"
                    :title="`Cancel “${task.name}” — it won't fire`"
                    :aria-label="`Cancel ${task.name}`"
                    @click.stop="cancelTask(task.id)"
                  >
                    <NoSymbolIcon
                      class="w-4 h-4"
                      aria-hidden="true"
                    />
                  </button>
                  <!-- Cancelled (either type) → Re-enable (re-arm the schedule). -->
                  <button
                    v-if="!selectMode && task.status === 'CANCELLED'"
                    type="button"
                    class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
                    :title="isRecurring(task)
                      ? `Re-enable “${task.name}” — resume at its next scheduled fire`
                      : `Re-enable “${task.name}” — re-arm its scheduled fire`"
                    :aria-label="`Re-enable ${task.name}`"
                    @click.stop="reenableTask(task.id)"
                  >
                    <ArrowPathIcon
                      class="w-4 h-4"
                      aria-hidden="true"
                    />
                  </button>
                  <!-- Failed / lost → Retry (reset retries and rerun). -->
                  <button
                    v-if="!selectMode && (task.status === 'FAILED' || task.status === 'LOST')"
                    type="button"
                    class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                    :title="`Retry “${task.name}”`"
                    :aria-label="`Retry ${task.name}`"
                    @click.stop="retryTask(task.id)"
                  >
                    <ArrowPathIcon
                      class="w-4 h-4"
                      aria-hidden="true"
                    />
                  </button>
                  <button
                    v-if="!selectMode"
                    type="button"
                    class="p-1 text-fg-muted hover:text-red-700 dark:hover:text-red-400 transition-colors"
                    :title="`Permanently delete “${task.name}” and its run history`"
                    :aria-label="`Delete ${task.name}`"
                    @click.stop="deleteTask(task)"
                  >
                    <TrashIcon
                      class="w-4 h-4"
                      aria-hidden="true"
                    />
                  </button>
                </div>
              </td>
            </tr>
            <tr
              v-if="expandedIds.has(task.id)"
              class="bg-muted/20"
            >
              <td
                :colspan="tableColspan"
                class="px-4 py-3"
              >
                <div class="grid gap-6 md:grid-cols-2">
                  <!-- Left column: Instructions stacked over the JCLAW-420
                       Channel editor; Run history fills the right column. -->
                  <div class="space-y-6">
                    <!-- JCLAW-426: task name, read-only with an inline editor
                     behind Edit. Name is required — the editor blocks an empty
                     value before PATCH; the backend re-validates and 400s. -->
                    <section>
                      <div class="flex items-center justify-between mb-1.5">
                        <div class="text-xs uppercase tracking-wider font-medium text-fg-muted">
                          Name
                        </div>
                        <button
                          v-if="editingNameId !== task.id"
                          type="button"
                          class="inline-flex items-center gap-1 text-xs text-fg-muted hover:text-fg-strong transition-colors bg-transparent border-0 cursor-pointer"
                          @click="startEditName(task)"
                        >
                          <PencilSquareIcon
                            class="h-3 w-3"
                            aria-hidden="true"
                          />
                          Edit
                        </button>
                      </div>

                      <!-- Read-only -->
                      <p
                        v-if="editingNameId !== task.id"
                        class="text-xs text-fg-primary"
                      >
                        {{ task.name }}
                      </p>

                      <!-- Inline editor -->
                      <div
                        v-else
                        class="space-y-2"
                      >
                        <input
                          v-model="editName"
                          type="text"
                          aria-label="Task name"
                          placeholder="Task name…"
                          class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong placeholder-fg-muted focus:outline-hidden focus:border-ring transition-colors"
                          @keyup.enter="saveName(task)"
                        >
                        <div class="flex items-center gap-2 pt-0.5">
                          <span class="flex-1" />
                          <button
                            type="button"
                            :disabled="savingName"
                            class="px-2 py-1 text-xs bg-muted border border-input text-fg-muted hover:text-fg-strong disabled:opacity-50 cursor-pointer"
                            @click="cancelEditName"
                          >
                            Cancel
                          </button>
                          <button
                            type="button"
                            :disabled="savingName"
                            class="inline-flex items-center gap-1 px-2 py-1 text-xs bg-muted border border-emerald-600 text-emerald-700 dark:text-emerald-400 hover:bg-emerald-600/10 disabled:opacity-50 cursor-pointer"
                            @click="saveName(task)"
                          >
                            <CheckIcon
                              class="h-3.5 w-3.5"
                              aria-hidden="true"
                            />
                            {{ savingName ? 'Saving…' : 'Save' }}
                          </button>
                        </div>
                        <p
                          v-if="nameError"
                          class="text-xs text-red-700 dark:text-red-400"
                        >
                          {{ nameError }}
                        </p>
                      </div>
                    </section>

                    <!-- JCLAW-1062/1068: what this fire may do — tool allow-list and the
                     origin that decides fire-time trust. Origin rises only through Trust. -->
                    <TaskPermissions
                      :enabled-tool-names="task.enabledToolNames"
                      :origin-channel="task.originChannel"
                      :model-provider="task.modelProvider"
                      :model-id="task.modelId"
                      @trust="trustTask(task)"
                    />

                    <!-- Instructions: the JCLAW-260 step list, read-only by
                     default with an inline editor (slice E) behind Edit. -->
                    <section>
                      <div class="flex items-center justify-between mb-1.5">
                        <div class="text-xs uppercase tracking-wider font-medium text-fg-muted">
                          Instructions
                        </div>
                        <button
                          v-if="editingId !== task.id"
                          type="button"
                          class="inline-flex items-center gap-1 text-xs text-fg-muted hover:text-fg-strong transition-colors bg-transparent border-0 cursor-pointer"
                          @click="startEditSteps(task)"
                        >
                          <PencilSquareIcon
                            class="h-3 w-3"
                            aria-hidden="true"
                          />
                          Edit
                        </button>
                      </div>

                      <!-- Read-only view (numbered when multi-step, verbatim for one).
                           steps parsed per-row now that several rows can be open. -->
                      <template v-if="editingId !== task.id">
                        <ol
                          v-if="stepsFor(task).length > 1"
                          class="list-decimal list-inside space-y-0.5 text-xs text-fg-primary"
                        >
                          <li
                            v-for="(step, i) in stepsFor(task)"
                            :key="i"
                          >
                            {{ step }}
                          </li>
                        </ol>
                        <p
                          v-else-if="stepsFor(task).length === 1"
                          class="text-xs text-fg-primary whitespace-pre-wrap"
                        >
                          {{ stepsFor(task)[0] }}
                        </p>
                        <p
                          v-else
                          class="text-xs text-fg-muted italic"
                        >
                          No instructions
                        </p>
                      </template>

                      <!-- Inline editor: add / edit / reorder / remove → PATCH. -->
                      <div
                        v-else
                        class="space-y-2"
                      >
                        <div
                          v-for="(step, i) in editSteps"
                          :key="i"
                          class="flex items-start gap-1.5"
                        >
                          <span class="text-xs text-fg-muted font-mono mt-1.5 w-4 text-right shrink-0">{{ i + 1 }}</span>
                          <textarea
                            v-model="editSteps[i]"
                            rows="2"
                            :aria-label="`Step ${i + 1}`"
                            placeholder="Step instruction…"
                            class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-xs text-fg-strong placeholder-fg-muted focus:outline-hidden focus:border-ring transition-colors resize-y"
                          />
                          <div class="flex flex-col gap-0.5 shrink-0">
                            <button
                              type="button"
                              :disabled="i === 0"
                              :aria-label="`Move step ${i + 1} up`"
                              class="w-6 h-6 inline-flex items-center justify-center text-fg-muted hover:text-fg-strong disabled:opacity-30 disabled:cursor-not-allowed"
                              @click="moveStep(i, -1)"
                            >
                              <ArrowUpIcon
                                class="h-3 w-3"
                                aria-hidden="true"
                              />
                            </button>
                            <button
                              type="button"
                              :disabled="i === editSteps.length - 1"
                              :aria-label="`Move step ${i + 1} down`"
                              class="w-6 h-6 inline-flex items-center justify-center text-fg-muted hover:text-fg-strong disabled:opacity-30 disabled:cursor-not-allowed"
                              @click="moveStep(i, 1)"
                            >
                              <ArrowDownIcon
                                class="h-3 w-3"
                                aria-hidden="true"
                              />
                            </button>
                            <button
                              type="button"
                              :aria-label="`Remove step ${i + 1}`"
                              class="w-6 h-6 inline-flex items-center justify-center text-fg-muted hover:text-red-700 dark:hover:text-red-400"
                              @click="removeStep(i)"
                            >
                              <XMarkIcon
                                class="h-3 w-3"
                                aria-hidden="true"
                              />
                            </button>
                          </div>
                        </div>
                        <div class="flex items-center gap-2 pt-0.5">
                          <button
                            type="button"
                            class="inline-flex items-center gap-1 text-xs text-fg-muted hover:text-fg-strong bg-transparent border-0 cursor-pointer"
                            @click="addStep"
                          >
                            <PlusIcon
                              class="h-3.5 w-3.5"
                              aria-hidden="true"
                            />
                            Add step
                          </button>
                          <span class="flex-1" />
                          <button
                            type="button"
                            :disabled="savingSteps"
                            class="px-2 py-1 text-xs bg-muted border border-input text-fg-muted hover:text-fg-strong disabled:opacity-50 cursor-pointer"
                            @click="cancelEditSteps"
                          >
                            Cancel
                          </button>
                          <button
                            type="button"
                            :disabled="savingSteps"
                            class="inline-flex items-center gap-1 px-2 py-1 text-xs bg-muted border border-emerald-600 text-emerald-700 dark:text-emerald-400 hover:bg-emerald-600/10 disabled:opacity-50 cursor-pointer"
                            @click="saveSteps(task)"
                          >
                            <CheckIcon
                              class="h-3.5 w-3.5"
                              aria-hidden="true"
                            />
                            {{ savingSteps ? 'Saving…' : 'Save' }}
                          </button>
                        </div>
                        <p
                          v-if="stepsError"
                          class="text-xs text-red-700 dark:text-red-400"
                        >
                          {{ stepsError }}
                        </p>
                      </div>
                    </section>
                    <!-- JCLAW-420: delivery (output channel), read-only with an
                     inline editor behind Edit. The text input takes a raw
                     JCLAW-417 grammar string (tool:NAME, telegram:ID, none, …);
                     the backend re-validates on PATCH and 400s with a message. -->
                    <section>
                      <div class="flex items-center justify-between mb-1.5">
                        <div class="text-xs uppercase tracking-wider font-medium text-fg-muted">
                          Channel
                        </div>
                        <button
                          v-if="editingDeliveryId !== task.id"
                          type="button"
                          class="inline-flex items-center gap-1 text-xs text-fg-muted hover:text-fg-strong transition-colors bg-transparent border-0 cursor-pointer"
                          @click="startEditDelivery(task)"
                        >
                          <PencilSquareIcon
                            class="h-3 w-3"
                            aria-hidden="true"
                          />
                          Edit
                        </button>
                      </div>

                      <!-- Read-only view: the humanized 3-state label. -->
                      <p
                        v-if="editingDeliveryId !== task.id"
                        class="text-xs text-fg-primary font-mono"
                      >
                        {{ deliveryLabel(task) }}
                      </p>

                      <!-- JCLAW-455: preflight reachability advisory for a Slack channel the
                       bot can't reach (private/uninvited). Lazily fetched on expand. -->
                      <p
                        v-if="editingDeliveryId !== task.id && deliveryAdvisories[task.id]"
                        class="mt-1 flex items-start gap-1 text-xs text-amber-700 dark:text-amber-400"
                      >
                        <span aria-hidden="true">⚠</span>
                        <span>{{ deliveryAdvisories[task.id] }}</span>
                      </p>

                      <!-- Inline editor: raw grammar string → PATCH delivery. Explicit
                       v-if (not v-else): the JCLAW-455 advisory <p> above sits between this
                       and the read-only label, so a v-else would bind to the advisory's
                       condition and render the editor in read-only mode. -->
                      <div
                        v-if="editingDeliveryId === task.id"
                        class="space-y-2"
                      >
                        <input
                          v-model="editDelivery"
                          type="text"
                          aria-label="Delivery channel"
                          placeholder="e.g. slack:#daily-briefings, telegram:123, tool:send_gmail_message, none"
                          class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong placeholder-fg-muted focus:outline-hidden focus:border-ring transition-colors"
                          @keydown.enter.prevent="saveDelivery(task)"
                        >

                        <!-- JCLAW-457: always-present, collapsible grammar helper. Native
                         <details> keeps it space-conserving (closed by default) and a11y-friendly. -->
                        <details class="text-xs text-fg-muted">
                          <summary class="cursor-pointer select-none hover:text-fg-strong transition-colors">
                            What can I put here?
                          </summary>
                          <div class="mt-1.5 space-y-1.5 border-l border-input pl-2.5">
                            <p>Where the task's output goes — a channel destination, an in-run tool, or nowhere:</p>
                            <ul class="space-y-1">
                              <li>
                                <code class="font-mono text-fg-strong">slack:#daily-briefings</code>
                                — a Slack channel by name (or
                                <code class="font-mono text-fg-strong">slack:C0123ABCD</code> by id)
                              </li>
                              <li>
                                <code class="font-mono text-fg-strong">telegram:12345</code>
                                — a Telegram chat id
                              </li>
                              <li>
                                <code class="font-mono text-fg-strong">whatsapp:+15551234567</code>
                                — a WhatsApp number (E.164)
                              </li>
                              <li>
                                <code class="font-mono text-fg-strong">tool:send_gmail_message</code>
                                — the agent delivers in-run via that tool
                              </li>
                              <li>
                                <code class="font-mono text-fg-strong">none</code>
                                — no delivery; the output stays in the run
                              </li>
                            </ul>
                            <p>
                              Slack private channels: the bot must be a member — add it under the
                              channel's Integrations (or
                              <code class="font-mono text-fg-strong">/invite</code> it) so it can post
                              and you get notified.
                            </p>
                          </div>
                        </details>

                        <div class="flex items-center gap-2 pt-0.5">
                          <span class="flex-1" />
                          <button
                            type="button"
                            :disabled="savingDelivery"
                            class="px-2 py-1 text-xs bg-muted border border-input text-fg-muted hover:text-fg-strong disabled:opacity-50 cursor-pointer"
                            @click="cancelEditDelivery"
                          >
                            Cancel
                          </button>
                          <button
                            type="button"
                            :disabled="savingDelivery"
                            class="inline-flex items-center gap-1 px-2 py-1 text-xs bg-muted border border-emerald-600 text-emerald-700 dark:text-emerald-400 hover:bg-emerald-600/10 disabled:opacity-50 cursor-pointer"
                            @click="saveDelivery(task)"
                          >
                            <CheckIcon
                              class="h-3.5 w-3.5"
                              aria-hidden="true"
                            />
                            {{ savingDelivery ? 'Saving…' : 'Save' }}
                          </button>
                        </div>
                        <p
                          v-if="deliveryError"
                          class="text-xs text-red-700 dark:text-red-400"
                        >
                          {{ deliveryError }}
                        </p>
                      </div>
                    </section>

                    <!-- JCLAW-1106: per-task timezone override, read-only with an
                     inline editor behind Edit. CRON/SCHEDULED only — the other two
                     types are duration-based and ignore the field entirely. -->
                    <section v-if="task.type === 'CRON' || task.type === 'SCHEDULED'">
                      <div class="flex items-center justify-between mb-1.5">
                        <div class="text-xs uppercase tracking-wider font-medium text-fg-muted">
                          Timezone
                        </div>
                        <button
                          v-if="editingTimezoneId !== task.id"
                          type="button"
                          class="inline-flex items-center gap-1 text-xs text-fg-muted hover:text-fg-strong transition-colors bg-transparent border-0 cursor-pointer"
                          @click="startEditTimezone(task)"
                        >
                          <PencilSquareIcon
                            class="h-3 w-3"
                            aria-hidden="true"
                          />
                          Edit
                        </button>
                      </div>

                      <p
                        v-if="editingTimezoneId !== task.id"
                        class="text-xs text-fg-primary font-mono"
                      >
                        {{ timezoneLabel(task) }}
                      </p>

                      <div
                        v-else
                        class="space-y-2"
                      >
                        <select
                          v-model="editTimezone"
                          aria-label="Task timezone"
                          class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong focus:outline-hidden focus:border-ring transition-colors"
                        >
                          <option value="">
                            Inherit the default{{ timezoneDefault ? ` (${timezoneDefault})` : '' }}
                          </option>
                          <option
                            v-for="tz in timezoneOptions"
                            :key="tz"
                            :value="tz"
                          >
                            {{ tz }}
                          </option>
                        </select>
                        <div class="flex items-center gap-2">
                          <button
                            type="button"
                            :disabled="savingTimezone"
                            class="px-2 py-1 text-xs bg-muted border border-input text-fg-muted hover:text-fg-strong disabled:opacity-50 cursor-pointer"
                            @click="cancelEditTimezone"
                          >
                            Cancel
                          </button>
                          <button
                            type="button"
                            :disabled="savingTimezone"
                            class="inline-flex items-center gap-1 px-2 py-1 text-xs bg-muted border border-emerald-600 text-emerald-700 dark:text-emerald-400 hover:bg-emerald-600/10 disabled:opacity-50 cursor-pointer"
                            @click="saveTimezone(task)"
                          >
                            <CheckIcon
                              class="h-3.5 w-3.5"
                              aria-hidden="true"
                            />
                            {{ savingTimezone ? 'Saving…' : 'Save' }}
                          </button>
                        </div>
                        <p
                          v-if="timezoneError"
                          class="text-xs text-red-700 dark:text-red-400"
                        >
                          {{ timezoneError }}
                        </p>
                      </div>
                    </section>
                  </div>
                  <!-- Run history: lazy-loaded TaskRuns, most-recent first. -->
                  <section>
                    <div class="text-xs uppercase tracking-wider font-medium text-fg-muted mb-1.5">
                      Run history
                    </div>
                    <p
                      v-if="runsLoading[task.id]"
                      class="text-xs text-fg-muted"
                    >
                      Loading…
                    </p>
                    <p
                      v-else-if="runsError[task.id]"
                      class="text-xs text-red-700 dark:text-red-400"
                    >
                      {{ runsError[task.id] }}
                    </p>
                    <p
                      v-else-if="!runsByTask[task.id]?.length"
                      class="text-xs text-fg-muted italic"
                    >
                      No runs yet
                    </p>
                    <ul
                      v-else
                      class="space-y-1.5"
                    >
                      <li
                        v-for="run in runsByTask[task.id]"
                        :key="run.id"
                      >
                        <button
                          type="button"
                          class="w-full text-left text-xs border-l-2 border-border pl-2 py-0.5 bg-transparent cursor-pointer hover:border-emerald-500 hover:bg-muted/40 transition-colors"
                          :aria-label="`View execution trace for this run`"
                          @click="openTrace(run, task.id)"
                        >
                          <div class="flex flex-wrap items-center gap-2">
                            <span
                              :class="statusColors[run.status ?? '']"
                              class="font-mono"
                            >{{ run.status }}</span>
                            <span class="text-fg-muted">{{ run.startedAt ? formatDateTime(run.startedAt, zoneForTaskRender(task)) : '—' }}</span>
                            <span
                              v-if="run.durationMs != null"
                              class="text-fg-muted"
                            >· {{ (run.durationMs / 1000).toFixed(1) }}s</span>
                            <span
                              v-else-if="run.status === 'RUNNING'"
                              class="text-blue-700 dark:text-blue-400"
                            >· {{ elapsedSince(run.startedAt) }} elapsed</span>
                            <span
                              v-if="run.deliveryStatus && run.deliveryStatus !== 'NOT_REQUESTED'"
                              class="text-fg-muted"
                            >· {{ run.deliveryStatus }}</span>
                          </div>
                          <p
                            v-if="run.error"
                            class="text-red-700 dark:text-red-400 mt-0.5 whitespace-pre-wrap break-words"
                          >
                            {{ run.error }}
                          </p>
                          <p
                            v-else-if="run.outputSummary"
                            class="text-fg-muted mt-0.5 whitespace-pre-wrap break-words line-clamp-3"
                          >
                            {{ run.outputSummary }}
                          </p>
                          <p
                            v-else-if="run.status === 'RUNNING' && run.latestTurnPreview"
                            class="text-blue-700 dark:text-blue-300 mt-0.5 whitespace-pre-wrap break-words line-clamp-2 italic"
                          >
                            {{ run.latestTurnPreview }}
                          </p>
                        </button>
                      </li>
                    </ul>
                  </section>
                </div>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
    </div>

    <ScheduleCalendar
      v-else-if="view === 'calendar' && !tasksError"
      :items="tasks ?? []"
      @open-run="openTraceForRun"
    />

    <!-- PeekPanel: turn-by-turn execution trace for a clicked TaskRun (slice P). -->
    <PeekPanel
      :open="peekOpen"
      :title="peekTitle"
      :description="peekSubtitle"
      @update:open="closeTrace"
    >
      <div
        v-if="peekCodingRuns.length"
        class="mb-4 space-y-2"
        data-testid="trace-coding-runs"
      >
        <h3 class="text-xs font-medium uppercase tracking-wider text-fg-muted">
          Coding runs
        </h3>
        <CodingRunMonitor
          v-for="run in peekCodingRuns"
          :key="run.id"
          :run-id="run.id"
          :recorded-status="run.status"
        />
      </div>
      <p
        v-if="peekLoading"
        class="text-sm text-fg-muted"
      >
        Loading trace…
      </p>
      <p
        v-else-if="peekError"
        class="text-sm text-red-700 dark:text-red-400"
      >
        {{ peekError }}
      </p>
      <p
        v-else-if="!peekMessages.length"
        class="text-sm text-fg-muted italic"
      >
        No transcript for this run (e.g. a reminder, which skips the agent).
      </p>
      <div
        v-else
        class="space-y-3"
      >
        <div class="flex justify-end">
          <button
            type="button"
            class="inline-flex items-center gap-1 px-2 py-1 text-xs bg-muted border border-input text-fg-muted hover:text-fg-strong hover:border-ring cursor-pointer"
            @click="exportTrace"
          >
            Export JSON
          </button>
        </div>
        <div
          v-for="msg in peekMessages"
          :key="msg.id"
          :class="msg.role === 'user' ? 'ml-8' : msg.role === 'tool' ? 'ml-4' : ''"
        >
          <div class="flex items-center gap-2 mb-0.5">
            <span class="text-xs font-mono uppercase text-fg-muted">{{ msg.role }}</span>
            <span class="text-xs text-fg-muted">turn {{ msg.turnIndex }}</span>
            <span
              v-if="msg.truncated"
              class="text-xs text-amber-700 dark:text-amber-400"
            >truncated</span>
          </div>
          <p
            v-if="msg.reasoning"
            class="text-xs text-fg-muted italic border-l-2 border-border pl-2 mb-1 whitespace-pre-wrap break-words"
          >
            {{ msg.reasoning }}
          </p>
          <div
            v-if="msg.content"
            class="bg-muted border border-border px-3 py-2 text-sm text-fg-primary whitespace-pre-wrap break-words"
          >
            {{ msg.content }}
          </div>
          <pre
            v-if="msg.toolCalls"
            class="bg-muted border border-border px-2 py-1 text-xs text-fg-muted overflow-x-auto mt-1 whitespace-pre-wrap break-words"
          >{{ msg.toolCalls }}</pre>
          <pre
            v-if="msg.toolResults"
            class="bg-muted border border-border px-2 py-1 text-xs text-fg-muted overflow-x-auto mt-1 whitespace-pre-wrap break-words"
          >{{ msg.toolResults }}</pre>
        </div>
      </div>
    </PeekPanel>
  </div>
</template>
