<script setup lang="ts">
import type { ApiErrorDetails, Breaker, McpServer, McpServerSummary, McpTestResult, McpToolInfo } from '~/types/api'
import { isSensitiveKey } from '~/utils/secrets'
import McpServerDefaults from '~/components/McpServerDefaults.vue'
import { ArrowPathIcon, BeakerIcon, BoltIcon, ChevronDownIcon, ChevronRightIcon, PlusIcon, TrashIcon, XMarkIcon } from '@heroicons/vue/24/outline'

const { data: servers, refresh } = await useFetch<McpServerSummary[]>('/api/mcp-servers')
const { mutate, error: mutationError, errorDetails: formErrorDetails } = useApiMutation()
// The row switch and delete: kept apart from the form's mutation so its error is not shown twice.
const { mutate: mutateServer, errorDetails: serverError } = useApiMutation()
const { confirm } = useConfirm()

type TransportKind = 'STDIO' | 'HTTP'

// A secret loaded from the server keeps the name and mask it came with (JCLAW-1331).
interface KeyValueRow { key: string, value: string, savedKey?: string, savedMask?: string }
interface FormState {
  id: number | null
  name: string
  enabled: boolean
  offerViewToolsEverywhere: boolean
  // JF-396, JF-718: the operator's three loosenings of the fence a STDIO server starts behind.
  runUnfenced: boolean
  fenceReadableRaw: string
  mayOpenApps: boolean
  transport: TransportKind
  command: string
  argsRaw: string
  envRows: KeyValueRow[]
  url: string
  headerRows: KeyValueRow[]
  protocol: McpServer['protocol']
  // The server merges env and headers by key, so a saved key the form dropped must be sent as null.
  savedEnvKeys: string[]
  savedHeaderKeys: string[]
}

const editing = ref<FormState | null>(null)
const expandedRowId = ref<number | null>(null)
/**
 * Disclosure state for the per-tool list. Independent of expandedRowId
 * (which governs the edit panel) so the operator can have the tools list
 * open on one row while editing another — different intents, different
 * affordances.
 */
const expandedToolsRowId = ref<number | null>(null)
// JF-137: the list carries no tools, so an expanded row reads its own server's route.
const expandedTools = ref<McpToolInfo[] | null>(null)
const expandedToolsError = ref<ApiErrorDetails | null>(null)
const toolLoads = useLatestRequest()
async function toggleToolsExpand(id: number) {
  if (expandedToolsRowId.value === id) {
    expandedToolsRowId.value = null
    return
  }
  expandedToolsRowId.value = id
  expandedTools.value = null
  expandedToolsError.value = null
  const token = toolLoads.begin()
  try {
    const server = await $fetch<McpServer>(`/api/mcp-servers/${id}`)
    if (toolLoads.isCurrent(token)) expandedTools.value = server.tools
  }
  catch (e) {
    if (toolLoads.isCurrent(token)) expandedToolsError.value = apiErrorDetails(e)
  }
}
// Keyed by server id: two rows can test at once, and each shows only its own answer.
type ShownTestResult = Pick<McpTestResult, 'success' | 'message'>
const testResults = ref(new Map<number, ShownTestResult>())
const testingIds = ref(new Set<number>())
const saveError = ref<string | null>(null)

/**
 * Banner auto-dismiss for the inline test-result row. After this many ms
 * the banner clears itself and the row collapses back to its normal
 * shape — operators don't have to manually dismiss long stack-trace
 * failure messages. Each server has its own timer, so a second row's
 * answer neither cancels the first row's clear nor lets it wipe the second.
 */
const TEST_RESULT_DISMISS_MS = 6000
const testResultDismissTimers = new Map<number, ReturnType<typeof setTimeout>>()
let unmounted = false

function clearTestResultDismissTimer(id: number) {
  clearTimeout(testResultDismissTimers.get(id))
  testResultDismissTimers.delete(id)
}

function clearTestResultDismissTimers() {
  testResultDismissTimers.forEach(timer => clearTimeout(timer))
  testResultDismissTimers.clear()
}

function dropTestResult(id: number) {
  clearTestResultDismissTimer(id)
  testResults.value.delete(id)
}

function clearTestResults() {
  clearTestResultDismissTimers()
  testResults.value.clear()
}

function showTestResult(id: number, result: ShownTestResult) {
  if (unmounted) return
  clearTestResultDismissTimer(id)
  testResults.value.set(id, result)
  testResultDismissTimers.set(id, setTimeout(() => dropTestResult(id), TEST_RESULT_DISMISS_MS))
}

onBeforeUnmount(() => {
  unmounted = true
  clearTestResultDismissTimers()
})

// Stable ID prefix used to scope every form input — both add and edit
// flows share one editing form so reusing one prefix across both is
// fine. The IDs satisfy `vuejs-accessibility/label-has-for` which wants
// labels to both nest a control AND carry a matching `for=`.
const formId = useId()

function blankForm(): FormState {
  return {
    id: null,
    name: '',
    enabled: true,
    offerViewToolsEverywhere: false,
    runUnfenced: false,
    fenceReadableRaw: '',
    mayOpenApps: false,
    transport: 'STDIO',
    command: '',
    argsRaw: '',
    envRows: [{ key: '', value: '' }],
    url: '',
    headerRows: [{ key: '', value: '' }],
    protocol: 'AUTOMATIC',
    savedEnvKeys: [],
    savedHeaderKeys: [],
  }
}

function savedSecret(key: string, mask: string): KeyValueRow {
  return { key, value: '', savedKey: key, savedMask: mask }
}

// Renamed, a secret is no longer the one saved under that name, so it needs a value again.
function isSavedSecret(row: KeyValueRow): boolean {
  return row.savedMask !== undefined && row.key.trim() === row.savedKey
}

function formFromServer(s: McpServerSummary): FormState {
  // The server masks env values with sensitive names and every header value, as ConfigService does.
  const envRows = Object.entries(s.env || {}).map(([key, value]) => isSensitiveKey(key) ? savedSecret(key, value) : { key, value })
  if (envRows.length === 0) envRows.push({ key: '', value: '' })
  const headerRows = Object.entries(s.headers || {}).map(([key, value]) => savedSecret(key, value))
  if (headerRows.length === 0) headerRows.push({ key: '', value: '' })
  return {
    id: s.id,
    name: s.name,
    enabled: s.enabled,
    offerViewToolsEverywhere: s.offerViewToolsEverywhere ?? false,
    runUnfenced: s.runUnfenced ?? false,
    fenceReadableRaw: (s.fenceReadable ?? []).join('\n'),
    mayOpenApps: s.mayOpenApps ?? false,
    transport: s.transport,
    command: s.command || '',
    argsRaw: (s.args || []).join('\n'),
    envRows,
    url: s.url || '',
    headerRows,
    protocol: s.protocol ?? 'AUTOMATIC',
    savedEnvKeys: Object.keys(s.env || {}),
    savedHeaderKeys: Object.keys(s.headers || {}),
  }
}

function openAddForm() {
  editing.value = blankForm()
  expandedRowId.value = null
  clearTestResults()
  saveError.value = null
}

function openEditForm(s: McpServerSummary) {
  editing.value = formFromServer(s)
  expandedRowId.value = s.id
  clearTestResults()
  saveError.value = null
}

function cancelEdit() {
  editing.value = null
  expandedRowId.value = null
  clearTestResults()
  saveError.value = null
}

function rowsToMap(rows: KeyValueRow[], savedKeys: string[]): Record<string, string | null> {
  const out: Record<string, string | null> = {}
  for (const r of rows) {
    // An untouched secret goes back as its mask, which the server swaps for the stored value.
    if (r.key.trim()) out[r.key.trim()] = r.value === '' && isSavedSecret(r) ? r.savedMask! : r.value
  }
  for (const key of savedKeys) {
    if (!(key in out)) out[key] = null
  }
  return out
}

function buildPayload(form: FormState) {
  const base: Record<string, unknown> = {
    name: form.name.trim(),
    enabled: form.enabled,
    offerViewToolsEverywhere: form.offerViewToolsEverywhere,
    transport: form.transport,
    protocol: form.protocol,
  }
  if (form.transport === 'STDIO') {
    base.command = form.command.trim()
    base.args = form.argsRaw.split('\n').map(s => s.trim()).filter(s => s.length > 0)
    base.env = rowsToMap(form.envRows, form.savedEnvKeys)
    base.runUnfenced = form.runUnfenced
    base.fenceReadable = form.fenceReadableRaw.split('\n').map(s => s.trim()).filter(s => s.length > 0)
    base.mayOpenApps = form.mayOpenApps
  }
  else {
    base.url = form.url.trim()
    base.headers = rowsToMap(form.headerRows, form.savedHeaderKeys)
  }
  return base
}

async function saveForm() {
  if (!editing.value) return
  saveError.value = null
  const form = editing.value
  if (!form.name.trim()) {
    saveError.value = 'Name is required'
    return
  }
  const payload = buildPayload(form)
  const url = form.id == null ? '/api/mcp-servers' : `/api/mcp-servers/${form.id}`
  const method = form.id == null ? 'POST' : 'PUT'
  let result = await mutate<McpServer>(url, { method, body: payload })
  if (result == null) {
    const accepted = await acceptedProjectFiles(formErrorDetails.value)
    if (accepted) result = await mutate<McpServer>(url, { method, body: { ...payload, acceptProjectFiles: accepted } })
  }
  if (result == null) {
    saveError.value = mutationError.value || 'Save failed'
    return
  }
  await refresh()
  editing.value = null
  expandedRowId.value = null
  // A newly-created or edited server enters CONNECTING immediately; drop the
  // watcher out of its idle wait so the badge tracks from the first tick.
  kick()
}

async function toggleEnabled(s: McpServerSummary) {
  const url = `/api/mcp-servers/${s.id}`
  const body = { enabled: !s.enabled }
  const result = await mutateServer<McpServer>(url, { method: 'PUT', body })
  if (result == null) {
    const accepted = await acceptedProjectFiles(serverError.value)
    if (accepted) await mutateServer<McpServer>(url, { method: 'PUT', body: { ...body, acceptProjectFiles: accepted } })
  }
  await refresh()
  kick()
}

/**
 * JF-797: on Linux the server refuses a save that would accept project files no save has confirmed where a loosened
 * server starts, listing them; once the operator accepts them here, the same save goes again naming them.
 */
async function acceptedProjectFiles(details: Readonly<ApiErrorDetails> | null): Promise<string[] | null> {
  const paths = details?.status === 409 ? details.paths : undefined
  if (!details || !paths?.length) return null
  const ok = await confirm({ title: 'Accept new project files?', message: details.message, confirmText: 'Accept and save' })
  return ok ? [...paths] : null
}

// Live connection status for as long as the page is open. Owns its own timer
// and unmount cleanup; kick() collapses its idle wait after a mutation.
const { kick } = useMcpStatusWatcher(servers, refresh)

// Tool-call breakers, keyed mcp:<server>. A server never called has none.
const { byName: breakersByName, refresh: refreshBreakers } = useBreakers()
const expandedBreakerRowId = ref<number | null>(null)

function breakerOf(s: McpServerSummary) {
  return breakersByName.value.get(`mcp:${s.name}`)
}

/** A breaker that is not serving opens its row by itself; a serving one only on request. */
function breakerRowShown(s: McpServerSummary) {
  const b = breakerOf(s)
  return !!b && (b.state !== 'CLOSED' || expandedBreakerRowId.value === s.id)
}

function toggleBreakerRow(id: number) {
  expandedBreakerRowId.value = expandedBreakerRowId.value === id ? null : id
}

const breakerIconClass: Record<Breaker['state'], string> = {
  CLOSED: 'text-fg-muted hover:text-fg-strong',
  HALF_OPEN: 'text-amber-700 dark:text-amber-400',
  OPEN: 'text-red-700 dark:text-red-400',
}
const breakerAccentClass: Record<Breaker['state'], string> = {
  CLOSED: 'border-l-border',
  HALF_OPEN: 'border-l-amber-500',
  OPEN: 'border-l-red-500',
}

async function deleteServer(s: McpServerSummary) {
  const ok = await confirm({
    title: `Delete MCP server "${s.name}"?`,
    message: 'Disconnects the server, removes it from the registry, and clears all per-agent allowlist entries. The action is audited as MCP_TOOL_UNREGISTER and cannot be undone.',
    confirmText: 'Delete',
    variant: 'danger',
  })
  if (!ok) return
  await mutateServer(`/api/mcp-servers/${s.id}`, { method: 'DELETE' })
  await refresh()
}

async function testServer(s: McpServerSummary) {
  const id = s.id
  dropTestResult(id)
  testingIds.value.add(id)
  // One mutation per call: the form's error is the save's refusal, and two rows can test at once.
  const probe = useApiMutation()
  try {
    const result = await probe.mutate<McpTestResult>(`/api/mcp-servers/${id}/test`, {
      method: 'POST',
      body: {},
    })
    // A 2xx body that is no test result, such as an HTML page, counts as a failure.
    showTestResult(id, typeof result?.message === 'string'
      ? result
      : { success: false, message: probe.errorDetails.value?.message || 'Test failed.' })
  }
  finally {
    testingIds.value.delete(id)
  }
}

async function testFromForm() {
  if (editing.value?.id == null) {
    saveError.value = 'Save first, then test connection.'
    return
  }
  await testServer({ id: editing.value.id } as McpServerSummary)
}

function formatSwitchedAt(iso: string) {
  return new Date(iso).toLocaleString()
}

const statusBadgeClass: Record<McpServer['status'], string> = {
  CONNECTED: 'text-green-700 dark:text-green-400 border-current',
  CONNECTING: 'text-yellow-700 dark:text-yellow-400 border-current',
  DISCONNECTED: 'text-fg-muted border-current',
  ERROR: 'text-red-700 dark:text-red-400 border-current',
}
// Hues the status badges do not use, so a version never reads as a connection state.
const generationPillClass: Record<number, string> = {
  1: 'text-cyan-700 dark:text-cyan-400 bg-cyan-400/10 border-current',
  2: 'text-violet-700 dark:text-violet-400 bg-violet-500/10 border-current',
}

function addEnvRow() {
  editing.value?.envRows.push({ key: '', value: '' })
}
function removeEnvRow(i: number) {
  if (!editing.value) return
  editing.value.envRows.splice(i, 1)
  if (editing.value.envRows.length === 0) editing.value.envRows.push({ key: '', value: '' })
}
function addHeaderRow() {
  editing.value?.headerRows.push({ key: '', value: '' })
}
function removeHeaderRow(i: number) {
  if (!editing.value) return
  editing.value.headerRows.splice(i, 1)
  if (editing.value.headerRows.length === 0) editing.value.headerRows.push({ key: '', value: '' })
}
</script>

<template>
  <div>
    <div class="flex items-center justify-between mb-6">
      <h1 class="text-lg font-semibold text-fg-strong">
        MCP Servers
      </h1>
      <button
        type="button"
        class="inline-flex items-center gap-1.5 text-xs px-3 py-1.5 bg-emerald-700 hover:bg-emerald-800 text-white"
        @click="openAddForm"
      >
        <PlusIcon class="w-4 h-4" />
        Add server
      </button>
    </div>

    <p class="text-sm text-fg-muted mb-4">
      MCP (Model Context Protocol) servers let your agents reach external systems —
      Jira, Confluence, GitHub, your filesystem, and so on — through a standard
      action protocol. Add a server here, and the actions it exposes become
      available to any agent you grant access to. Each agent's allowed servers
      are configured per-agent on the
      <NuxtLink
        to="/agents"
        class="underline decoration-dotted hover:text-fg-strong"
      >
        Agents page
      </NuxtLink>. Deleting a server disconnects it and revokes every agent's access.
    </p>

    <!-- Add form (when no row is being edited) -->
    <div
      v-if="editing && editing.id == null"
      class="mb-6 border border-emerald-600/40 bg-surface-elevated p-4"
    >
      <div class="flex items-center justify-between mb-3">
        <h2 class="text-sm font-semibold text-fg-strong">
          New MCP server
        </h2>
        <button
          type="button"
          class="p-0.5 -m-0.5 text-fg-muted hover:text-fg-strong"
          aria-label="Cancel"
          @click="cancelEdit"
        >
          <XMarkIcon class="w-5 h-5" />
        </button>
      </div>

      <form
        class="space-y-4"
        @submit.prevent="saveForm"
      >
        <div class="flex items-end gap-4">
          <label
            :for="`${formId}-name`"
            class="flex-1 min-w-0 block"
          >
            <span class="block text-xs text-fg-muted mb-1">Name</span>
            <input
              :id="`${formId}-name`"
              v-model="editing.name"
              type="text"
              required
              pattern="^[a-zA-Z0-9_][a-zA-Z0-9_-]{0,63}$"
              placeholder="github"
              class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 focus:outline-hidden"
            >
          </label>
          <label
            :for="`${formId}-enabled`"
            class="flex items-center gap-2"
          >
            <input
              :id="`${formId}-enabled`"
              v-model="editing.enabled"
              type="checkbox"
            >
            <span class="text-xs text-fg-muted">Enabled</span>
          </label>
        </div>

        <label
          :for="`${formId}-view-tools`"
          class="flex items-center gap-2"
        >
          <input
            :id="`${formId}-view-tools`"
            v-model="editing.offerViewToolsEverywhere"
            type="checkbox"
            data-testid="mcp-view-tools-everywhere"
          >
          <span class="text-xs text-fg-muted">Offer view tools on every channel</span>
        </label>

        <fieldset class="min-w-0">
          <legend class="block text-xs text-fg-muted mb-1">
            Transport
          </legend>
          <div class="flex gap-4">
            <label
              :for="`${formId}-stdio`"
              class="flex items-center gap-2 text-sm"
            >
              <input
                :id="`${formId}-stdio`"
                v-model="editing.transport"
                type="radio"
                value="STDIO"
              >
              <span>STDIO</span>
            </label>
            <label
              :for="`${formId}-http`"
              class="flex items-center gap-2 text-sm"
            >
              <input
                :id="`${formId}-http`"
                v-model="editing.transport"
                type="radio"
                value="HTTP"
              >
              <span>HTTP (Streamable)</span>
            </label>
          </div>
        </fieldset>

        <div
          v-if="editing.transport === 'STDIO'"
          class="space-y-3 border-l-2 border-emerald-600/40 pl-3"
        >
          <label
            :for="`${formId}-command`"
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">Command</span>
            <input
              :id="`${formId}-command`"
              v-model="editing.command"
              type="text"
              required
              placeholder="npx"
              class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
            >
          </label>
          <label
            :for="`${formId}-args`"
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">Arguments (one per line)</span>
            <textarea
              :id="`${formId}-args`"
              v-model="editing.argsRaw"
              rows="3"
              placeholder="-y&#10;@modelcontextprotocol/server-github"
              class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
            />
          </label>
          <fieldset class="min-w-0">
            <legend class="block text-xs text-fg-muted mb-1">
              Environment variables
            </legend>
            <div class="space-y-1.5">
              <div
                v-for="(row, i) in editing.envRows"
                :key="`add-env-${i}`"
                class="flex gap-2 items-center"
              >
                <input
                  v-model="row.key"
                  type="text"
                  placeholder="KEY"
                  aria-label="Environment variable name"
                  class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                >
                <SecretField
                  v-if="isSensitiveKey(row.key)"
                  v-model="row.value"
                  form
                  :saved="isSavedSecret(row)"
                  label="Environment variable value"
                  placeholder="value"
                  input-class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                />
                <input
                  v-else
                  v-model="row.value"
                  type="text"
                  placeholder="value"
                  aria-label="Environment variable value"
                  class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                >
                <button
                  type="button"
                  class="text-fg-muted hover:text-red-700 dark:hover:text-red-400 p-1"
                  aria-label="Remove env var"
                  @click="removeEnvRow(i)"
                >
                  <TrashIcon class="w-4 h-4" />
                </button>
              </div>
            </div>
            <button
              type="button"
              class="mt-1.5 text-xs text-fg-muted hover:text-fg-strong inline-flex items-center gap-1"
              @click="addEnvRow"
            >
              <PlusIcon class="w-3.5 h-3.5" />
              Add env var
            </button>
          </fieldset>
          <label
            :for="`${formId}-fence-readable`"
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">Files in JClaw's own folders it may read (one per line)</span>
            <textarea
              :id="`${formId}-fence-readable`"
              v-model="editing.fenceReadableRaw"
              rows="2"
              placeholder="/path/to/jclaw/certs/service-account.json"
              data-testid="mcp-fence-readable"
              class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
            />
          </label>
          <label
            :for="`${formId}-may-open-apps`"
            class="flex items-center gap-2"
          >
            <input
              :id="`${formId}-may-open-apps`"
              v-model="editing.mayOpenApps"
              type="checkbox"
              data-testid="mcp-may-open-apps"
            >
            <span class="text-xs text-fg-muted">May open apps, files and links on a Mac, such as an app it starts or a sign-in page</span>
          </label>
          <label
            :for="`${formId}-run-unfenced`"
            class="flex items-center gap-2"
          >
            <input
              :id="`${formId}-run-unfenced`"
              v-model="editing.runUnfenced"
              type="checkbox"
              data-testid="mcp-run-unfenced"
            >
            <span class="text-xs text-fg-muted">Run without the fence, for a program that cannot run in a sandbox, such as Chrome</span>
          </label>
        </div>

        <div
          v-else
          class="space-y-3 border-l-2 border-emerald-600/40 pl-3"
        >
          <label
            :for="`${formId}-url`"
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">Endpoint URL</span>
            <input
              :id="`${formId}-url`"
              v-model="editing.url"
              type="url"
              required
              placeholder="https://mcp.example.com/v1/mcp"
              class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
            >
          </label>
          <fieldset class="min-w-0">
            <legend class="block text-xs text-fg-muted mb-1">
              Headers
            </legend>
            <div class="space-y-1.5">
              <div
                v-for="(row, i) in editing.headerRows"
                :key="`add-hdr-${i}`"
                class="flex gap-2 items-center"
              >
                <input
                  v-model="row.key"
                  type="text"
                  placeholder="Header-Name"
                  aria-label="Header name"
                  class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                >
                <SecretField
                  v-model="row.value"
                  form
                  :saved="isSavedSecret(row)"
                  label="Header value"
                  placeholder="value"
                  input-class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                />
                <button
                  type="button"
                  class="text-fg-muted hover:text-red-700 dark:hover:text-red-400 p-1"
                  aria-label="Remove header"
                  @click="removeHeaderRow(i)"
                >
                  <TrashIcon class="w-4 h-4" />
                </button>
              </div>
            </div>
            <button
              type="button"
              class="mt-1.5 text-xs text-fg-muted hover:text-fg-strong inline-flex items-center gap-1"
              @click="addHeaderRow"
            >
              <PlusIcon class="w-3.5 h-3.5" />
              Add header
            </button>
          </fieldset>
        </div>

        <div
          v-if="saveError"
          class="text-xs text-red-700 dark:text-red-400 border border-current bg-red-400/5 p-2"
        >
          {{ saveError }}
        </div>

        <div class="flex items-center gap-2 pt-2">
          <button
            type="submit"
            class="text-xs px-3 py-1.5 bg-emerald-700 hover:bg-emerald-800 text-white"
          >
            Create
          </button>
          <button
            type="button"
            class="text-xs px-3 py-1.5 text-fg-muted hover:text-fg-strong ml-auto"
            @click="cancelEdit"
          >
            Cancel
          </button>
        </div>
      </form>
    </div>

    <ApiErrorAlert
      :error="serverError"
      class="mb-4"
    />
    <div class="bg-surface-elevated border border-border overflow-x-auto">
      <table class="w-full text-sm">
        <thead>
          <tr class="border-b border-border text-left text-xs text-fg-muted">
            <th class="px-4 py-2.5 font-medium">
              Name
            </th>
            <th class="px-4 py-2.5 font-medium">
              Transport
            </th>
            <th class="px-4 py-2.5 font-medium">
              Endpoint
            </th>
            <th class="px-4 py-2.5 font-medium">
              Status
            </th>
            <th class="px-4 py-2.5 font-medium">
              Version
            </th>
            <th class="px-4 py-2.5 font-medium">
              Tools
            </th>
            <th class="px-4 py-2.5 font-medium text-right">
              Actions
            </th>
          </tr>
        </thead>
        <tbody class="divide-y divide-border">
          <template
            v-for="server in servers"
            :key="server.id"
          >
            <tr>
              <td class="px-4 py-2.5 text-fg-primary font-medium">
                {{ server.name }}
                <span
                  v-if="server.duplicateOf"
                  class="ml-2 text-xs text-amber-700 dark:text-amber-400 border border-amber-400/40 px-1 whitespace-nowrap"
                  :title="`Same transport and configuration as ${server.duplicateOf}. It runs a second process and lists every action twice.`"
                  data-testid="mcp-duplicate-of"
                >duplicate of {{ server.duplicateOf }}</span>
              </td>
              <td class="px-4 py-2.5 text-fg-muted font-mono text-xs">
                {{ server.transport }}
              </td>
              <td class="px-4 py-2.5 text-fg-muted font-mono text-xs truncate max-w-xs">
                {{ server.transport === 'HTTP' ? server.url : `${server.command || ''} ${(server.args || []).join(' ')}`.trim() }}
              </td>
              <td class="px-4 py-2.5">
                <span
                  class="text-xs font-mono px-1.5 py-px rounded-sm border"
                  :class="statusBadgeClass[server.status]"
                  :title="server.lastError || ''"
                >{{ server.status }}</span>
              </td>
              <td class="px-4 py-2.5">
                <span
                  v-if="server.protocolGeneration"
                  class="text-xs font-mono px-1.5 py-px rounded-sm border"
                  :class="generationPillClass[server.protocolGeneration]"
                  :title="`JClaw last connected with MCP v${server.protocolGeneration} (revision ${server.protocolVersion})`"
                  data-testid="mcp-protocol-version"
                >v{{ server.protocolGeneration }}</span>
                <span
                  v-else
                  class="text-xs text-fg-muted"
                  title="Not connected yet"
                >—</span>
              </td>
              <td class="px-4 py-2.5 text-fg-muted text-xs">
                <button
                  v-if="server.toolCount > 0"
                  type="button"
                  class="inline-flex items-center gap-1 hover:text-fg-strong transition-colors"
                  :title="expandedToolsRowId === server.id ? 'Hide tool list' : 'Show tool list'"
                  :aria-label="expandedToolsRowId === server.id ? `Hide ${server.toolCount} tools for ${server.name}` : `Show ${server.toolCount} tools for ${server.name}`"
                  :aria-expanded="expandedToolsRowId === server.id"
                  @click="toggleToolsExpand(server.id)"
                >
                  <ChevronRightIcon
                    class="w-3 h-3 transition-transform"
                    :class="{ 'rotate-90': expandedToolsRowId === server.id }"
                  />
                  {{ server.toolCount }}
                </button>
                <span v-else>0</span>
              </td>
              <td class="px-4 py-2.5 text-right">
                <div class="flex items-center justify-end gap-3">
                  <button
                    type="button"
                    class="relative w-9 h-5 rounded-full transition-colors"
                    :class="server.enabled ? 'bg-emerald-600 hover:bg-emerald-700 dark:hover:bg-emerald-600' : 'bg-muted hover:bg-neutral-300 ring-1 ring-inset ring-input dark:ring-0'"
                    :title="server.enabled ? 'Disable' : 'Enable'"
                    role="switch"
                    :aria-checked="server.enabled"
                    :aria-label="`${server.name} server`"
                    @click="toggleEnabled(server)"
                  >
                    <span
                      class="block w-4 h-4 rounded-full bg-white transition-transform"
                      :class="server.enabled ? 'translate-x-4' : 'translate-x-0.5'"
                    />
                  </button>
                  <button
                    type="button"
                    class="text-xs text-fg-muted hover:text-fg-strong transition-colors flex items-center gap-1"
                    @click="expandedRowId === server.id ? cancelEdit() : openEditForm(server)"
                  >
                    Edit
                    <ChevronDownIcon
                      class="w-3 h-3 transition-transform"
                      :class="expandedRowId === server.id ? 'rotate-180' : ''"
                    />
                  </button>
                  <button
                    v-if="breakerOf(server)"
                    type="button"
                    class="transition-colors"
                    :class="breakerIconClass[breakerOf(server)!.state]"
                    :title="`Circuit breaker ${breakerOf(server)!.state.replace('_', ' ').toLowerCase()}`"
                    :aria-label="`Circuit breaker for ${server.name}`"
                    :aria-expanded="breakerRowShown(server)"
                    :data-testid="`mcp-breaker-toggle-${server.name}`"
                    @click="toggleBreakerRow(server.id)"
                  >
                    <BoltIcon
                      class="w-4 h-4"
                      aria-hidden="true"
                    />
                  </button>
                  <!-- Holds the icon column steady on a server that has no breaker yet. -->
                  <span
                    v-else
                    class="w-4 h-4"
                    aria-hidden="true"
                  />
                  <button
                    type="button"
                    class="text-fg-muted hover:text-fg-strong transition-colors disabled:opacity-50 disabled:cursor-wait"
                    :title="testingIds.has(server.id) ? 'Testing…' : 'Test connection'"
                    :aria-label="`Test connection to ${server.name}`"
                    :disabled="testingIds.has(server.id)"
                    @click="testServer(server)"
                  >
                    <ArrowPathIcon
                      v-if="testingIds.has(server.id)"
                      class="w-4 h-4 animate-spin"
                    />
                    <BeakerIcon
                      v-else
                      class="w-4 h-4"
                    />
                  </button>
                  <button
                    type="button"
                    class="text-fg-muted hover:text-red-700 dark:hover:text-red-400 transition-colors"
                    :title="`Delete ${server.name}`"
                    :aria-label="`Delete ${server.name}`"
                    @click="deleteServer(server)"
                  >
                    <TrashIcon class="w-4 h-4" />
                  </button>
                </div>
              </td>
            </tr>

            <tr
              v-if="breakerRowShown(server)"
              :data-testid="`mcp-breaker-row-${server.name}`"
            >
              <td
                colspan="7"
                class="bg-muted/30 px-4 py-2.5 border-l-2"
                :class="breakerAccentClass[breakerOf(server)!.state]"
              >
                <div class="flex flex-wrap items-center gap-x-3 gap-y-1.5">
                  <span class="text-xs text-fg-muted shrink-0">Circuit breaker</span>
                  <BreakerControl
                    :breaker="breakerOf(server)!"
                    class="flex-1"
                    :data-testid="`mcp-breaker-${server.name}`"
                    @changed="refreshBreakers()"
                  />
                </div>
              </td>
            </tr>

            <!-- Read-only per-tool list. Phase 6 removed individual
                 toggling; this disclosure exists so the operator can
                 still see what each server advertises (name + LLM
                 description) without diving into the agent edit panel. -->
            <!-- The toolCount check closes the row when a refresh finds the server has lost its tools,
                 which also hides the only button that could close it. -->
            <tr v-if="expandedToolsRowId === server.id && server.toolCount > 0">
              <td
                colspan="7"
                class="bg-muted/30 px-0 py-0"
              >
                <ApiErrorAlert
                  v-if="expandedToolsError"
                  :error="expandedToolsError"
                  class="m-4"
                />
                <p
                  v-else-if="!expandedTools"
                  role="status"
                  class="px-4 py-2.5 text-xs text-fg-muted"
                  data-testid="mcp-tools-loading"
                >
                  Loading tools…
                </p>
                <p
                  v-else-if="expandedTools.length === 0"
                  class="px-4 py-2.5 text-xs text-fg-muted"
                  data-testid="mcp-tools-none"
                >
                  The server advertises no tools right now.
                </p>
                <!-- Tool catalogue: hairline-divided list inside a
                     bordered card. Each entry is name (mono accent) +
                     description (muted body), with a header bar that
                     names the count so an operator can tell at a
                     glance whether they're looking at the full set
                     (e.g. 119 google-workspace actions) without
                     scanning to the bottom. -->
                <div
                  v-else
                  class="border-y border-border"
                >
                  <div class="flex items-center justify-between px-4 py-2 bg-muted/40 border-b border-border">
                    <span class="text-xs uppercase tracking-wider font-medium text-fg-muted">
                      Tools
                    </span>
                    <span class="text-xs font-mono tabular-nums text-fg-muted">
                      {{ expandedTools.length }}
                    </span>
                  </div>
                  <ol class="divide-y divide-border/60">
                    <li
                      v-for="(tool, idx) in expandedTools"
                      :key="tool.name"
                      class="grid grid-cols-[2.5rem_1fr] items-baseline gap-x-3 px-4 py-2.5 hover:bg-muted/40 transition-colors"
                    >
                      <span class="text-xs font-mono tabular-nums text-fg-muted select-none">
                        {{ String(idx + 1).padStart(3, '0') }}
                      </span>
                      <div class="flex flex-col gap-0.5 min-w-0">
                        <span class="font-mono text-xs text-fg-strong">{{ tool.name }}</span>
                        <span
                          v-if="tool.description"
                          class="text-xs text-fg-muted leading-relaxed"
                        >{{ tool.description }}</span>
                      </div>
                    </li>
                  </ol>
                </div>
              </td>
            </tr>

            <!-- Inline edit panel — same input structure as the add form -->
            <tr v-if="expandedRowId === server.id && editing && editing.id === server.id">
              <td
                colspan="7"
                class="bg-muted/30 p-4"
              >
                <form
                  class="space-y-4"
                  @submit.prevent="saveForm"
                >
                  <div class="flex items-end gap-4">
                    <label
                      :for="`edit-${server.id}-name`"
                      class="flex-1 min-w-0 block"
                    >
                      <span class="block text-xs text-fg-muted mb-1">Name</span>
                      <input
                        :id="`edit-${server.id}-name`"
                        v-model="editing.name"
                        type="text"
                        required
                        pattern="^[a-zA-Z0-9_][a-zA-Z0-9_-]{0,63}$"
                        class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 focus:outline-hidden"
                      >
                    </label>
                    <label
                      :for="`edit-${server.id}-enabled`"
                      class="flex items-center gap-2"
                    >
                      <input
                        :id="`edit-${server.id}-enabled`"
                        v-model="editing.enabled"
                        type="checkbox"
                      >
                      <span class="text-xs text-fg-muted">Enabled</span>
                    </label>
                  </div>

                  <label
                    :for="`edit-${server.id}-view-tools`"
                    class="flex items-center gap-2"
                  >
                    <input
                      :id="`edit-${server.id}-view-tools`"
                      v-model="editing.offerViewToolsEverywhere"
                      type="checkbox"
                      data-testid="mcp-view-tools-everywhere"
                    >
                    <span class="text-xs text-fg-muted">Offer view tools on every channel</span>
                  </label>

                  <fieldset class="min-w-0">
                    <legend class="block text-xs text-fg-muted mb-1">
                      Transport
                    </legend>
                    <div class="flex gap-4">
                      <label
                        :for="`edit-${server.id}-stdio`"
                        class="flex items-center gap-2 text-sm"
                      >
                        <input
                          :id="`edit-${server.id}-stdio`"
                          v-model="editing.transport"
                          type="radio"
                          value="STDIO"
                        >
                        <span>STDIO</span>
                      </label>
                      <label
                        :for="`edit-${server.id}-http`"
                        class="flex items-center gap-2 text-sm"
                      >
                        <input
                          :id="`edit-${server.id}-http`"
                          v-model="editing.transport"
                          type="radio"
                          value="HTTP"
                        >
                        <span>HTTP (Streamable)</span>
                      </label>
                    </div>
                  </fieldset>

                  <div>
                    <div class="flex items-end gap-4">
                      <label
                        :for="`edit-${server.id}-protocol`"
                        class="block"
                      >
                        <span class="block text-xs text-fg-muted mb-1">Protocol</span>
                        <select
                          :id="`edit-${server.id}-protocol`"
                          v-model="editing.protocol"
                          class="bg-surface border border-input text-sm text-fg-strong px-2 py-1 focus:outline-hidden"
                        >
                          <option value="AUTOMATIC">Automatic</option>
                          <option value="HANDSHAKE">Handshake</option>
                        </select>
                      </label>
                      <span
                        class="text-xs text-fg-muted pb-1.5"
                        data-testid="mcp-protocol-last-version"
                      >{{ server.protocolGeneration ? `Last connected with MCP v${server.protocolGeneration}` : 'Not connected yet' }}</span>
                    </div>
                    <p class="text-xs text-fg-muted mt-1">
                      Automatic asks the server on every connect whether it speaks MCP v2 and uses it if so.
                      Handshake always connects with MCP v1, for a server that misbehaves on v2.
                    </p>
                    <p
                      v-if="server.protocolSwitchedAt && server.protocol === 'HANDSHAKE'"
                      class="text-xs text-amber-700 dark:text-amber-400 mt-1"
                      data-testid="mcp-protocol-switched"
                    >
                      JClaw switched this server to Handshake on {{ formatSwitchedAt(server.protocolSwitchedAt) }}:
                      {{ server.protocolSwitchReason }}. Set it back to Automatic to try MCP v2 again.
                    </p>
                  </div>

                  <div
                    v-if="editing.transport === 'STDIO'"
                    class="space-y-3 border-l-2 border-emerald-600/40 pl-3"
                  >
                    <label
                      :for="`edit-${server.id}-command`"
                      class="block"
                    >
                      <span class="block text-xs text-fg-muted mb-1">Command</span>
                      <input
                        :id="`edit-${server.id}-command`"
                        v-model="editing.command"
                        type="text"
                        required
                        class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                      >
                    </label>
                    <label
                      :for="`edit-${server.id}-args`"
                      class="block"
                    >
                      <span class="block text-xs text-fg-muted mb-1">Arguments (one per line)</span>
                      <textarea
                        :id="`edit-${server.id}-args`"
                        v-model="editing.argsRaw"
                        rows="3"
                        class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                      />
                    </label>
                    <fieldset class="min-w-0">
                      <legend class="block text-xs text-fg-muted mb-1">
                        Environment variables
                      </legend>
                      <div class="space-y-1.5">
                        <div
                          v-for="(row, i) in editing.envRows"
                          :key="`edit-env-${i}`"
                          class="flex gap-2 items-center"
                        >
                          <input
                            v-model="row.key"
                            type="text"
                            placeholder="KEY"
                            aria-label="Environment variable name"
                            class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                          >
                          <SecretField
                            v-if="isSensitiveKey(row.key)"
                            v-model="row.value"
                            form
                            :saved="isSavedSecret(row)"
                            label="Environment variable value"
                            placeholder="value"
                            input-class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                          />
                          <input
                            v-else
                            v-model="row.value"
                            type="text"
                            placeholder="value"
                            aria-label="Environment variable value"
                            class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                          >
                          <button
                            type="button"
                            class="text-fg-muted hover:text-red-700 dark:hover:text-red-400 p-1"
                            aria-label="Remove env var"
                            @click="removeEnvRow(i)"
                          >
                            <TrashIcon class="w-4 h-4" />
                          </button>
                        </div>
                      </div>
                      <button
                        type="button"
                        class="mt-1.5 text-xs text-fg-muted hover:text-fg-strong inline-flex items-center gap-1"
                        @click="addEnvRow"
                      >
                        <PlusIcon class="w-3.5 h-3.5" />
                        Add env var
                      </button>
                    </fieldset>
                    <label
                      :for="`edit-${server.id}-fence-readable`"
                      class="block"
                    >
                      <span class="block text-xs text-fg-muted mb-1">Files in JClaw's own folders it may read (one per line)</span>
                      <textarea
                        :id="`edit-${server.id}-fence-readable`"
                        v-model="editing.fenceReadableRaw"
                        rows="2"
                        placeholder="/path/to/jclaw/certs/service-account.json"
                        data-testid="mcp-fence-readable"
                        class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                      />
                    </label>
                    <label
                      :for="`edit-${server.id}-may-open-apps`"
                      class="flex items-center gap-2"
                    >
                      <input
                        :id="`edit-${server.id}-may-open-apps`"
                        v-model="editing.mayOpenApps"
                        type="checkbox"
                        data-testid="mcp-may-open-apps"
                      >
                      <span class="text-xs text-fg-muted">May open apps, files and links on a Mac, such as an app it starts or a sign-in page</span>
                    </label>
                    <label
                      :for="`edit-${server.id}-run-unfenced`"
                      class="flex items-center gap-2"
                    >
                      <input
                        :id="`edit-${server.id}-run-unfenced`"
                        v-model="editing.runUnfenced"
                        type="checkbox"
                        data-testid="mcp-run-unfenced"
                      >
                      <span class="text-xs text-fg-muted">Run without the fence, for a program that cannot run in a sandbox, such as Chrome</span>
                    </label>
                  </div>

                  <div
                    v-else
                    class="space-y-3 border-l-2 border-emerald-600/40 pl-3"
                  >
                    <label
                      :for="`edit-${server.id}-url`"
                      class="block"
                    >
                      <span class="block text-xs text-fg-muted mb-1">Endpoint URL</span>
                      <input
                        :id="`edit-${server.id}-url`"
                        v-model="editing.url"
                        type="url"
                        required
                        class="w-full bg-surface border border-input text-sm text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                      >
                    </label>
                    <fieldset class="min-w-0">
                      <legend class="block text-xs text-fg-muted mb-1">
                        Headers
                      </legend>
                      <div class="space-y-1.5">
                        <div
                          v-for="(row, i) in editing.headerRows"
                          :key="`edit-hdr-${i}`"
                          class="flex gap-2 items-center"
                        >
                          <input
                            v-model="row.key"
                            type="text"
                            placeholder="Header-Name"
                            aria-label="Header name"
                            class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                          >
                          <SecretField
                            v-model="row.value"
                            form
                            :saved="isSavedSecret(row)"
                            label="Header value"
                            placeholder="value"
                            input-class="flex-1 min-w-0 bg-surface border border-input text-xs text-fg-strong px-2 py-1 font-mono focus:outline-hidden"
                          />
                          <button
                            type="button"
                            class="text-fg-muted hover:text-red-700 dark:hover:text-red-400 p-1"
                            aria-label="Remove header"
                            @click="removeHeaderRow(i)"
                          >
                            <TrashIcon class="w-4 h-4" />
                          </button>
                        </div>
                      </div>
                      <button
                        type="button"
                        class="mt-1.5 text-xs text-fg-muted hover:text-fg-strong inline-flex items-center gap-1"
                        @click="addHeaderRow"
                      >
                        <PlusIcon class="w-3.5 h-3.5" />
                        Add header
                      </button>
                    </fieldset>
                  </div>

                  <div
                    v-if="testResults.has(server.id)"
                    class="text-xs p-2 border"
                    :class="testResults.get(server.id)?.success ? 'text-green-700 dark:text-green-400 border-current bg-green-400/5' : 'text-red-700 dark:text-red-400 border-current bg-red-400/5'"
                  >
                    <div class="font-medium">
                      {{ testResults.get(server.id)?.success ? '✓ Connection successful' : '✗ Connection failed' }}
                    </div>
                    <div
                      class="font-mono mt-1 whitespace-pre-line"
                      data-testid="mcp-test-message"
                    >
                      {{ testResults.get(server.id)?.message }}
                    </div>
                  </div>

                  <div
                    v-if="saveError"
                    class="text-xs text-red-700 dark:text-red-400 border border-current bg-red-400/5 p-2"
                  >
                    {{ saveError }}
                  </div>

                  <div class="flex items-center gap-2 pt-2">
                    <button
                      type="submit"
                      class="text-xs px-3 py-1.5 bg-emerald-700 hover:bg-emerald-800 text-white"
                    >
                      Save changes
                    </button>
                    <button
                      type="button"
                      class="text-xs px-3 py-1.5 border border-input text-fg-muted hover:text-fg-strong"
                      :disabled="testingIds.has(server.id)"
                      @click="testFromForm"
                    >
                      {{ testingIds.has(server.id) ? 'Testing…' : 'Test connection' }}
                    </button>
                    <button
                      type="button"
                      class="text-xs px-3 py-1.5 text-fg-muted hover:text-fg-strong ml-auto"
                      @click="cancelEdit"
                    >
                      Cancel
                    </button>
                  </div>
                </form>
              </td>
            </tr>

            <!-- Test result banner for collapsed rows -->
            <tr v-else-if="testResults.has(server.id)">
              <td
                colspan="7"
                class="bg-muted/30 px-4 py-2 text-xs whitespace-pre-line"
                :class="testResults.get(server.id)?.success ? 'text-green-700 dark:text-green-400' : 'text-red-700 dark:text-red-400'"
                data-testid="mcp-test-banner"
              >
                {{ testResults.get(server.id)?.success ? '✓ ' : '✗ ' }}{{ testResults.get(server.id)?.message }}
              </td>
            </tr>
          </template>
        </tbody>
      </table>
      <div
        v-if="!servers?.length"
        class="px-4 py-8 text-center text-sm text-fg-muted"
      >
        No MCP servers configured. Use "Add server" to connect one.
      </div>
    </div>

    <McpServerDefaults />
  </div>
</template>
